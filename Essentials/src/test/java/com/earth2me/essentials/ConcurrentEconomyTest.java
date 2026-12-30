package com.earth2me.essentials;

import com.earth2me.essentials.commands.Commandpay;
import com.earth2me.essentials.economy.vault.VaultEconomyProvider;
import net.ess3.api.MaxMoneyException;
import net.ess3.api.events.UserBalanceUpdateEvent;
import org.bukkit.OfflinePlayer;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.ServerMock;

import java.io.File;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Changes balances from several threads at once, like the regions of a Folia server and async tasks of other plugins do.
 */
public class ConcurrentEconomyTest {
    private static final int THREADS = 8;

    private Essentials ess;
    private ServerMock server;
    private VaultEconomyProvider vault;
    private ExecutorService threads;

    @BeforeEach
    void setUp() {
        server = MockBukkit.mock();
        server.addSimpleWorld("world");
        Essentials.TESTING = true;
        ess = MockBukkit.load(Essentials.class);
        new File(ess.getDataFolder(), "userdata").mkdirs();
        vault = new VaultEconomyProvider(ess);
        threads = Executors.newFixedThreadPool(THREADS);
    }

    @AfterEach
    void tearDown() {
        threads.shutdownNow();
        MockBukkit.unmock();
    }

    private User addUser(final String name, final long money) throws Exception {
        final User user = ess.getUser(server.addPlayer(name));
        user.setMoney(BigDecimal.valueOf(money));
        return user;
    }

    /**
     * Runs the task in all threads at once and returns the sum of the results.
     */
    private long runInAllThreads(final Callable<Long> task) throws Exception {
        final CyclicBarrier start = new CyclicBarrier(THREADS);
        final List<Future<Long>> futures = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            futures.add(threads.submit(() -> {
                start.await();
                return task.call();
            }));
        }
        long sum = 0;
        for (final Future<Long> future : futures) {
            sum += future.get(60, TimeUnit.SECONDS);
        }
        return sum;
    }

    private static void assertMoney(final long expected, final User user) {
        Assertions.assertEquals(0, BigDecimal.valueOf(expected).compareTo(user.getMoney()), user.getName() + " should have " + expected + " but has " + user.getMoney());
    }

    @Test
    public void testNoChangeIsLost() throws Exception {
        final long startMoney = 200;
        final List<User> users = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            users.add(addUser("account" + i, startMoney));
        }

        final AtomicInteger belowZero = new AtomicInteger();

        final long change = runInAllThreads(() -> {
            final ThreadLocalRandom random = ThreadLocalRandom.current();
            long sum = 0;
            for (int i = 0; i < 1500; i++) {
                final User user = users.get(random.nextInt(users.size()));
                final OfflinePlayer player = user.getBase();
                final int amount = random.nextInt(1, 100);
                switch (random.nextInt(4)) {
                    case 0:
                        if (vault.depositPlayer(player, amount).transactionSuccess()) {
                            sum += amount;
                        }
                        break;
                    case 1:
                        if (vault.withdrawPlayer(player, amount).transactionSuccess()) {
                            sum -= amount;
                        }
                        break;
                    case 2:
                        try {
                            new Trade(BigDecimal.valueOf(amount), ess).charge(user);
                            sum -= amount;
                        } catch (final ChargeException ignored) {
                        }
                        break;
                    default:
                        try {
                            user.payUser(users.get(random.nextInt(users.size())), BigDecimal.valueOf(amount));
                        } catch (final ChargeException ignored) {
                        }
                        break;
                }
                if (user.getMoney().signum() < 0) {
                    belowZero.incrementAndGet();
                }
            }
            return sum;
        });

        BigDecimal total = BigDecimal.ZERO;
        for (final User user : users) {
            total = total.add(user.getMoney());
        }
        Assertions.assertEquals(startMoney * users.size() + change, total.longValueExact(), "Sum of all balances");
        Assertions.assertEquals(0, belowZero.get(), "Times a balance was below zero");
    }

    @Test
    public void testSameMoneyIsNotSpentTwice() throws Exception {
        final User user = addUser("buyer", 0);
        for (int round = 0; round < 300; round++) {
            user.setMoney(BigDecimal.TEN);
            final long bought = runInAllThreads(() -> vault.withdrawPlayer(user.getBase(), 10).transactionSuccess() ? 1L : 0L);
            Assertions.assertEquals(1, bought, "Withdrawals of 10 which passed on a balance of 10, round " + round);
            assertMoney(0, user);
        }
    }

    @Test
    public void testPayOverMaxMoneyChangesNothing() throws Exception {
        final long max = ess.getSettings().getMaxMoney().longValueExact();
        final User sender = addUser("sender", 100);
        final User receiver = addUser("receiver", max - 5);

        Assertions.assertThrows(MaxMoneyException.class, () -> sender.payUser(receiver, BigDecimal.TEN));
        assertMoney(100, sender);
        assertMoney(max - 5, receiver);

        final Commandpay pay = new Commandpay();
        pay.setEssentials(ess);
        pay.run(server, sender, "pay", new String[] {"receiver", "10"});
        assertMoney(100, sender);
        assertMoney(max - 5, receiver);

        pay.run(server, sender, "pay", new String[] {"receiver", "5"});
        assertMoney(95, sender);
        assertMoney(max, receiver);
    }

    @Test
    public void testPayingYourselfChangesNothing() throws Exception {
        final long max = ess.getSettings().getMaxMoney().longValueExact();
        final User user = addUser("loner", max);
        user.payUser(user, BigDecimal.TEN);
        assertMoney(max, user);
    }

    @Test
    public void testInstancesOfOneUserShareTheBalance() throws Exception {
        final UUID uuid = UUID.randomUUID();
        final File file = new File(ess.getDataFolder(), "userdata/" + uuid + ".yml");
        Files.write(file.toPath(), "last-account-name: offline\nmoney: '100'\n".getBytes(StandardCharsets.UTF_8));

        final User first = ess.getUsers().loadUncachedUser(uuid);
        final User second = ess.getUsers().loadUncachedUser(uuid);
        Assertions.assertNotSame(first, second);

        runInAllThreads(() -> {
            for (int i = 0; i < 500; i++) {
                first.giveMoney(BigDecimal.ONE);
                second.giveMoney(BigDecimal.ONE);
            }
            return 0L;
        });
        assertMoney(100 + 1000 * THREADS, first);
        assertMoney(100 + 1000 * THREADS, second);

        // Whichever instance is saved last, the file has to end up with the current balance
        first.giveMoney(BigDecimal.ONE);
        second.cleanup();
        final String saved = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        Assertions.assertTrue(saved.contains("money: '" + (101 + 1000 * THREADS) + "'"), saved);
    }

    @Test
    public void testListenersChangingEachOthersAccountDoNotDeadlock() throws Exception {
        final User a = addUser("a", 100);
        final User b = addUser("b", 100);
        final CyclicBarrier bothInListener = new CyclicBarrier(2);
        final AtomicInteger nested = new AtomicInteger();

        server.getPluginManager().registerEvents(new Listener() {
            private final ThreadLocal<Boolean> inside = ThreadLocal.withInitial(() -> false);

            @EventHandler
            public void onBalanceUpdate(final UserBalanceUpdateEvent event) throws Exception {
                if (inside.get()) {
                    return;
                }
                inside.set(true);
                try {
                    bothInListener.await(10, TimeUnit.SECONDS);
                    final User other = event.getPlayer().getUniqueId().equals(a.getUUID()) ? b : a;
                    if (vault.depositPlayer(other.getBase(), 1).transactionSuccess()) {
                        nested.incrementAndGet();
                    }
                } catch (final IllegalStateException ignored) {
                    // Gave up instead of waiting forever
                } finally {
                    inside.set(false);
                }
            }
        }, ess);

        final Future<?> first = threads.submit(() -> vault.withdrawPlayer(a.getBase(), 10));
        final Future<?> second = threads.submit(() -> vault.withdrawPlayer(b.getBase(), 10));
        first.get(30, TimeUnit.SECONDS);
        second.get(30, TimeUnit.SECONDS);

        final BigDecimal total = a.getMoney().add(b.getMoney());
        Assertions.assertTrue(total.compareTo(BigDecimal.valueOf(180)) >= 0 && total.compareTo(BigDecimal.valueOf(180 + nested.get())) <= 0, "Sum of all balances: " + total);
    }
}
