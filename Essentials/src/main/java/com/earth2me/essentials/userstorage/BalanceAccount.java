package com.earth2me.essentials.userstorage;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The balance of one account and the lock that guards it.
 * <p>
 * Every {@link com.earth2me.essentials.User} instance of the same UUID shares one BalanceAccount (see
 * {@link ModernUserMap#getBalanceAccount(UUID)}), because the user cache can hand out a second instance for an account
 * while the first one is still in use.
 * <p>
 * Rules:
 * <ul>
 *     <li>The balance is read without the lock and only written while holding it.</li>
 *     <li>Two accounts are always locked through {@link #lockBoth}, in UUID order.</li>
 *     <li>Other plugins run while a lock is held (UserBalanceUpdateEvent can replace the new balance), and they may
 *     change another account from there, in any order. No wait is therefore unlimited: a thread that would be part of
 *     a deadlock gives up with an exception before it has changed anything.</li>
 * </ul>
 */
public final class BalanceAccount {
    private static final long WAIT_MILLIS = 10_000;
    // Used by a thread that already holds an account, so that it is the first one to give up in a deadlock.
    private static final long NESTED_WAIT_MILLIS = 1_000;
    private static final ThreadLocal<Integer> HELD_LOCKS = new ThreadLocal<>();

    private final UUID uuid;
    private final ReentrantLock lock = new ReentrantLock();
    private final AtomicReference<BigDecimal> balance = new AtomicReference<>();

    BalanceAccount(final UUID uuid) {
        this.uuid = uuid;
    }

    public BigDecimal getBalance() {
        return balance.get();
    }

    /**
     * Sets the balance loaded from disk, unless another User instance has already loaded this account.
     * Does not lock: users are loaded while the user cache holds its own lock.
     */
    public void initBalance(final BigDecimal loaded) {
        balance.compareAndSet(null, loaded);
    }

    public void setBalance(final BigDecimal value) {
        if (!lock.isHeldByCurrentThread()) {
            throw new IllegalMonitorStateException("Balance of " + uuid + " changed without holding its lock");
        }
        balance.set(value);
    }

    /**
     * @throws IllegalStateException if the lock could not be taken in time; nothing is locked then.
     */
    public void lock() {
        acquire(waitLimit());
    }

    public boolean tryLock() {
        if (!lock.tryLock()) {
            return false;
        }
        countHeld(1);
        return true;
    }

    public void unlock() {
        lock.unlock();
        countHeld(-1);
    }

    /**
     * Locks two accounts, which may be the same one. Release them with {@link #unlock()} on each.
     *
     * @throws IllegalStateException if a lock could not be taken in time; nothing is locked then.
     */
    public static void lockBoth(final BalanceAccount a, final BalanceAccount b) {
        final boolean inOrder = a.uuid.compareTo(b.uuid) <= 0;
        final BalanceAccount first = inOrder ? a : b;
        final BalanceAccount second = inOrder ? b : a;
        final long waitLimit = waitLimit();

        first.acquire(waitLimit);
        try {
            second.acquire(waitLimit);
        } catch (final RuntimeException | Error ex) {
            first.unlock();
            throw ex;
        }
    }

    private static long waitLimit() {
        return HELD_LOCKS.get() == null ? WAIT_MILLIS : NESTED_WAIT_MILLIS;
    }

    private void acquire(final long waitMillis) {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    if (!lock.tryLock(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                        throw new IllegalStateException("Balance of " + uuid + " is still locked after " + waitMillis + " ms, giving up without changing it: " + lock);
                    }
                    countHeld(1);
                    return;
                } catch (final InterruptedException ex) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void countHeld(final int change) {
        final Integer held = HELD_LOCKS.get();
        final int now = (held == null ? 0 : held) + change;
        if (now == 0) {
            HELD_LOCKS.remove();
        } else {
            HELD_LOCKS.set(now);
        }
    }
}
