/*
 * Copyright (c) 2025-2026 Auto1 Group
 * Maintainers: Auto1 DevOps Team
 * Lead Maintainer: Ayd Asraf
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License v3.0.
 *
 * Originally based on Artipie (https://github.com/artipie/artipie), MIT License.
 */
package com.auto1.pantera.auth.failedlogins;

import com.auto1.pantera.auth.signin.SignInFailures;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.auth.AuthRefusal;
import com.auto1.pantera.http.auth.LoginSource;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.metrics.MicrometerMetrics;
import com.auto1.pantera.settings.policy.FailedLoginsConfig;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * The failed logins of user names under the policy in force: whether a
 * login may be checked, what a failure and a success change, and who is
 * locked where. The one place that decides on failed sign-ins, for every
 * way of signing in.
 *
 * <p>Wrong passwords are counted per user name and client address. A user
 * delayed or locked at one address keeps signing in from the others. When
 * failures of a user come from the number of addresses the policy names,
 * the user is locked at every address (the full lock, the row
 * {@link FailedLoginStore#USER_WIDE} of the store). Every address a client
 * sends goes through {@link FailedLoginStore#addressOf(String)} here: a
 * client never names the row of the user, and a request without an address
 * counts in a bucket of its own that never adds to the full lock.</p>
 *
 * <p>Two kinds of failed sign-in are counted apart. A wrong password
 * ({@link #failed}) delays and then locks. A sign-in whose password was
 * accepted but whose second factor was not confirmed
 * ({@link #secondFactorFailed}) is no wrong password: it neither delays nor
 * locks, and after the policy's limit it pauses password sign-in of the
 * user at every address, so that no further push reaches the user's
 * phone.</p>
 *
 * <p>The policy is read on every decision, so a change in System Settings
 * applies to the next login. The counts live in a
 * {@link FailedLoginStore}; the rules live in {@link LoginState}.</p>
 *
 * <p>{@link #locked(String, String)} answers from the locks in force held
 * in memory, because every authenticated request asks it. They change at
 * once on the node that locks or unlocks and are loaded again by
 * {@link #refresh()}, which also picks up what other nodes and a manual
 * change of the table did, and every few minutes removes the rows that no
 * longer count.</p>
 *
 * @since 2.2.15
 */
public final class FailedLogins {

    /**
     * Logger name.
     */
    private static final String LOG = "com.auto1.pantera.auth";

    /**
     * Reason of a login refused because its user is locked.
     */
    private static final String LOCKED = "account_locked";

    /**
     * Reason of a login refused during a delay after wrong passwords.
     */
    private static final String DELAYED = "login_delayed";

    /**
     * Reason of a password sign-in refused during the pause after
     * unconfirmed second factors.
     */
    private static final String PAUSED = "sign_in_paused";

    /**
     * Credential of a login that was made with a password.
     */
    private static final String PASSWORD = "password";

    /**
     * Credential of a login that was made with an API key.
     */
    private static final String KEY = "api_key";

    /**
     * Event action of an unlock.
     */
    private static final String UNLOCK = "account_unlock";

    /**
     * Event action of a purge of the rows that no longer count.
     */
    private static final String PURGE = "failed_logins_purge";

    /**
     * Least time between two purges of a node.
     */
    private static final Duration PURGE_EVERY = Duration.ofMinutes(5L);

    /**
     * Most rows one purge removes.
     */
    private static final int PURGE_BATCH = 1_000;

    /**
     * Where the counts live.
     */
    private final FailedLoginStore store;

    /**
     * Policy in force.
     */
    private final Supplier<FailedLoginsConfig> config;

    /**
     * Locks in force, as last loaded or changed here: the counted names with
     * the addresses each is locked at, {@link FailedLoginStore#USER_WIDE}
     * for the lock of every address. A name without a lock in force has no
     * key.
     */
    private volatile Map<String, Set<String>> lockedNow;

    /**
     * Names whose failed logins still count
     * ({@link FailedLoginStore#counted(FailedLoginsConfig)}): what the store
     * listed at the last load, with the changes this node made since. A
     * login of such a name is checked, not answered from a remembered one,
     * so that its success ends the count.
     */
    private volatile Set<String> countedNow;

    /**
     * Guards the swap of {@link #countedNow} against a change made to it.
     */
    private final Object countedLock = new Object();

    /**
     * The sign-in failures report, or null when none is kept.
     */
    private volatile SignInFailures report;

    /**
     * Time of the store at the last purge of this node, or at its first
     * load; null before that.
     */
    private volatile Instant purged;

    /**
     * Ctor.
     *
     * @param store Where the counts live
     * @param config Policy in force, read on every decision
     */
    public FailedLogins(final FailedLoginStore store, final Supplier<FailedLoginsConfig> config) {
        this.store = store;
        this.config = config;
        this.lockedNow = Map.of();
        this.countedNow = ConcurrentHashMap.newKeySet();
    }

    /**
     * Send failed and refused password logins and unlocks to the sign-in
     * failures report.
     *
     * @param to The report
     */
    public void reportTo(final SignInFailures to) {
        this.report = to;
    }

    /**
     * The sign-in failures report this sends to.
     *
     * @return The report; empty when none is kept
     */
    public Optional<SignInFailures> report() {
        return Optional.ofNullable(this.report);
    }

    /**
     * Policy in force.
     *
     * @return Policy
     */
    public FailedLoginsConfig policy() {
        return this.config.get();
    }

    /**
     * Failures counted for a name, at every address together.
     *
     * @param name User name
     * @return State of the rows of the name combined
     */
    public LoginState state(final String name) {
        return this.store.total(name);
    }

    /**
     * Whether a password login for a name from a client address may be
     * checked now: refused while the user is locked at every address or at
     * this one, delayed after wrong passwords from this address, paused
     * after unconfirmed second factors from any. A lock that has ended by
     * itself is removed here: a lock of the address leaves that address with
     * a clean count, the lock of every address leaves every address so.
     *
     * @param name User name
     * @param address Client address of the login, null or empty when unknown
     * @return Admission
     */
    public Admission admission(final String name, final String address) {
        final String addr = FailedLoginStore.addressOf(address);
        final FailedLoginsConfig policy = this.config.get();
        final LoginState user = this.store.read(name, FailedLoginStore.USER_WIDE).state();
        final FailedLoginStore.Seen seen = this.store.read(name, addr);
        final Instant now = seen.now();
        final Admission res;
        if (user.lockExpired(now, policy)) {
            this.store.forget(name);
            this.release(name);
            this.count(name, false);
            FailedLogins.unlockedByTime(name, FailedLoginStore.USER_WIDE, policy);
            res = Admission.OPEN;
        } else {
            if (seen.state().lockExpired(now, policy)) {
                this.store.forget(name, addr);
                this.mark(name, addr, false);
                FailedLogins.unlockedByTime(name, addr, policy);
                // The address starts again; the pause of the user still holds.
                res = LoginState.NONE.admission(user, now, policy);
            } else {
                res = seen.state().admission(user, now, policy);
            }
        }
        return res;
    }

    /**
     * Count a failed login at the client address it came from. The failure
     * that reaches the limit locks that address; the one that brings the
     * failures of the user to the policy's number of addresses locks the
     * user at every address.
     *
     * @param name User name
     * @param origin Where the login came from; its client address is the
     *  address counted
     * @return What applies to the next login of the name from that address
     */
    public Admission failed(final String name, final LoginOrigin origin) {
        final String addr = FailedLoginStore.addressOf(origin.clientIp());
        final FailedLoginsConfig policy = this.config.get();
        final FailedLoginStore.Seen seen = this.store.fail(name, addr, policy, origin);
        final LoginState state = seen.state();
        if (state.failures() > 0) {
            this.count(name, true);
        }
        final SignInFailures noted = this.report;
        if (noted != null && FailedLogins.PASSWORD.equals(origin.credential())) {
            // A rejected key is reported as a key, by what rejected it.
            noted.failedPassword(
                name, new LoginSource(origin.clientIp(), origin.userAgent(), origin.path())
            );
        }
        if (state.locked() && !state.lockExpired(seen.now(), policy)) {
            this.mark(name, addr, true);
            if (state.lockedAt().equals(state.lastFailure())) {
                FailedLogins.lockRecorded();
                EcsLogger.warn(FailedLogins.LOG)
                    .message(
                        "User locked " + FailedLogins.where(addr) + " after " + state.failures()
                            + " failed logins (last from " + origin.path() + ", "
                            + origin.credential() + ")"
                    )
                    .eventCategory("authentication")
                    .eventAction("account_lock")
                    .eventOutcome("success")
                    .field("event.reason", FailedLogins.LOCKED)
                    .userContext(name)
                    .field("log.source", "application")
                    .log();
            }
        }
        final LoginState user = this.store.read(name, FailedLoginStore.USER_WIDE).state();
        if (user.locked() && !user.lockExpired(seen.now(), policy)) {
            this.mark(name, FailedLoginStore.USER_WIDE, true);
            if (user.lockedAt().equals(state.lastFailure())) {
                FailedLogins.lockRecorded();
                EcsLogger.warn(FailedLogins.LOG)
                    .message(
                        "User locked at every address: failed logins came from "
                            + policy.fullLockAddresses()
                            + " or more client addresses (the last one "
                            + FailedLogins.where(addr) + ", " + origin.path() + ", "
                            + origin.credential() + ")"
                    )
                    .eventCategory("authentication")
                    .eventAction("account_full_lock")
                    .eventOutcome("success")
                    .field("event.reason", FailedLogins.LOCKED)
                    .userContext(name)
                    .field("log.source", "application")
                    .log();
            }
        }
        return state.admission(user, seen.now(), policy);
    }

    /**
     * An API key of a name was rejected, whether it came as a password or
     * as a Bearer token. A name that is locked out of every credential at
     * the client address is refused as locked and not counted. Otherwise
     * the key counts as a failed login at that address when the policy says
     * so, until the name is locked there: a tool that repeats a stale key
     * must not write the count on every request. A key is never delayed,
     * since no identity provider is asked for it; the failure that locks the
     * name is refused as locked.
     *
     * @param name User name: the key's owner, or the name it was sent with
     * @param source Where the request came from
     * @return True when the key is refused as a lock, which is noted on the
     *  thread; false when the key's own reason stands
     */
    public boolean keyRejected(final String name, final LoginSource source) {
        boolean locked = false;
        if (this.locked(name, source.clientIp())) {
            this.refuse(Admission.LOCKED);
            locked = true;
        } else if (this.config.get().countRejectedKeys()
            && !this.passwordLocked(name, source.clientIp())) {
            final Admission after = this.failed(
                name,
                new LoginOrigin(
                    source.clientIp(), source.userAgent(), source.path(), FailedLogins.KEY
                )
            );
            if (after.kind() == Admission.Kind.LOCKED) {
                this.refuse(after);
                locked = true;
            }
        }
        return locked;
    }

    /**
     * Count a sign-in whose password was accepted but whose second factor
     * was not confirmed. It neither delays nor locks; the one that reaches
     * the policy's limit starts the pause of password sign-in, at every
     * address.
     *
     * @param name User name
     * @param source Where the sign-in came from
     * @return What applies to the next login of the name
     */
    public Admission secondFactorFailed(final String name, final LoginSource source) {
        final FailedLoginsConfig policy = this.config.get();
        final FailedLoginStore.Seen seen = this.store.unconfirmed(name, policy);
        final LoginState state = seen.state();
        final Instant paused = state.pausedUntil(policy);
        if (MicrometerMetrics.isInitialized()) {
            MicrometerMetrics.getInstance().recordSecondFactorFailure();
        }
        final SignInFailures noted = this.report;
        if (noted != null) {
            noted.unconfirmedSecondFactor(name, source, state.unconfirmed(), paused);
        }
        if (paused != null && state.unconfirmed() == policy.secondFactorLimit()) {
            if (MicrometerMetrics.isInitialized()) {
                MicrometerMetrics.getInstance().recordSignInPause();
            }
            EcsLogger.warn(FailedLogins.LOG)
                .message(
                    "Password sign-in of user paused for " + policy.secondFactorPauseMinutes()
                        + " minutes after " + state.unconfirmed()
                        + " sign-ins whose second factor was not confirmed (last from "
                        + source.path() + "); the password was accepted each time"
                )
                .eventCategory("authentication")
                .eventAction("sign_in_pause")
                .eventOutcome("success")
                .field("event.reason", FailedLogins.PAUSED)
                .field("user.name", name)
                .field("client.ip", source.clientIp())
                .field("log.source", "application")
                .log();
        }
        return state.admission(seen.now(), policy);
    }

    /**
     * A password login from a client address succeeded: the failures of
     * that address and the unconfirmed second factors of the user are
     * forgotten, and the count towards the lock of every address starts
     * again at the time of the success, so that the failures of other
     * addresses before it no longer count towards that lock unless their
     * address is locked: typos made between sign-ins never add up to it.
     * Those failures keep counting for the delay and the lock of their own
     * address: the right password from one machine says nothing about the
     * guesses of another, and a build that signs in every few seconds must
     * not reset them. A success ends no lock.
     *
     * <p>Nothing is written when the success has nothing to change: no
     * failure at its address, and no failure since the count last started
     * again ({@link LoginState#changedBySuccess(LoginState)}).</p>
     *
     * @param name User name
     * @param address Client address of the login, null or empty when unknown
     */
    public void succeeded(final String name, final String address) {
        final String addr = FailedLoginStore.addressOf(address);
        final LoginState here = this.store.read(name, addr).state();
        final LoginState user = this.store.read(name, FailedLoginStore.USER_WIDE).state();
        if (here.failures() > 0 || here.locked()
            || user.changedBySuccess(this.store.total(name))) {
            this.store.succeeded(name, addr);
            this.mark(name, addr, false);
        }
        // Also when another node has forgotten them already: the name is
        // no longer one whose logins have to be checked, unless another
        // address keeps its failures.
        if (this.store.total(name).failures() == 0) {
            this.count(name, false);
        }
    }

    /**
     * Whether a name is locked out of every credential at a client address:
     * its lock of every address or of this one is in force, and the policy
     * lets a lock block API keys, sessions and an identity provider's button
     * too. Answers from memory.
     *
     * @param name User name
     * @param address Client address of the request, null or empty when
     *  unknown
     * @return True when no credential of the name may be used from there
     */
    public boolean locked(final String name, final String address) {
        return this.config.get().lockAllCredentials() && this.passwordLocked(name, address);
    }

    /**
     * Whether the password sign-in of a name is locked at a client address:
     * its lock of every address or of this one is in force, whatever the
     * policy says about other credentials. Answers from memory.
     *
     * @param name User name
     * @param address Client address of the request, null or empty when
     *  unknown
     * @return True when a lock of the name holds at that address
     */
    public boolean passwordLocked(final String name, final String address) {
        final String addr = FailedLoginStore.addressOf(address);
        return this.locksOf(name)
            .map(at -> at.contains(FailedLoginStore.USER_WIDE) || at.contains(addr))
            .orElse(false);
    }

    /**
     * Whether the password sign-in of a name is locked at every address:
     * its full lock is in force. Answers from memory.
     *
     * @param name User name
     * @return True when the lock of every address holds
     */
    public boolean fullyLocked(final String name) {
        return this.locksOf(name)
            .map(at -> at.contains(FailedLoginStore.USER_WIDE))
            .orElse(false);
    }

    /**
     * Whether a lock of a name is in force somewhere: at one address at
     * least, or at every address. Answers from memory.
     *
     * @param name User name
     * @return True when the name has a lock in force
     */
    public boolean hasLock(final String name) {
        return this.locksOf(name).isPresent();
    }

    /**
     * Whether the next login of a name has to be checked, not answered
     * from a remembered one: the name has failed logins that still count
     * ({@link LoginState#pending(LoginState, Instant, FailedLoginsConfig)}),
     * as of the last load or a change on this node, or a lock at some
     * address. Answers from memory.
     *
     * @param name User name
     * @return True when a remembered login must not answer
     */
    public boolean pending(final String name) {
        return new FailedLoginStore.Counted(name).name()
            .map(
                counted -> this.countedNow.contains(counted)
                    || this.lockedNow.containsKey(counted)
            )
            .orElse(false);
    }

    /**
     * Locks in force, oldest lock first: one per locked address, and one of
     * address {@link FailedLoginStore#USER_WIDE} for a lock of every address.
     *
     * @return Locks in force
     */
    public List<LockedName> lockedNames() {
        return this.lockedNames(this.store.read("", FailedLoginStore.USER_WIDE).now());
    }

    /**
     * What is kept for a name, for an admin's view of a user.
     *
     * @param name User name
     * @return Count, lock and origin of the last failure; empty for a name
     *  without failed logins
     */
    public Optional<LockedName> details(final String name) {
        return this.store.entry(name);
    }

    /**
     * Load the locks in force again. With the lock switched off the
     * recorded locks are removed, so switching it on later brings no old
     * lock back. At most every {@link #PURGE_EVERY} from the first load,
     * remove up to {@link #PURGE_BATCH} rows that hold nothing that counts
     * any more ({@link FailedLoginStore#purge(FailedLoginsConfig, int)}),
     * before the locks are loaded: a name that comes back starts with what
     * it would have had anyway, and the table does not grow with every name
     * that ever failed. A lock among them that ended by time is recorded as
     * an automatic unlock, as a login that finds it ended records it. A
     * purge that fails is logged and tried again at the next time; the locks
     * are loaded all the same.
     */
    public void refresh() {
        if (this.config.get().lockAfterFailures() == 0) {
            final List<String> released = this.store.unlockAll();
            if (!released.isEmpty()) {
                FailedLogins.unlocked("lock_off", released.size());
                EcsLogger.info(FailedLogins.LOG)
                    .message(
                        released.size() + " locked users unlocked: the account lock was"
                            + " switched off"
                    )
                    .eventCategory("authentication")
                    .eventAction(FailedLogins.UNLOCK)
                    .eventOutcome("success")
                    .field("log.source", "application")
                    .log();
            }
        }
        final Instant now = this.store.read("", FailedLoginStore.USER_WIDE).now();
        this.purge(now);
        final Map<String, Set<String>> locks = new HashMap<>(16);
        for (final LockedName one : this.lockedNames(now)) {
            locks.computeIfAbsent(one.name(), name -> new HashSet<>(4)).add(one.address());
        }
        this.lockedNow = FailedLogins.frozen(locks);
        synchronized (this.countedLock) {
            // Read under the lock a local change takes: a failure counted
            // on this node is in the store before it is noted here, so it
            // is either in this list or added to the new set after it.
            final Set<String> counted = ConcurrentHashMap.newKeySet();
            counted.addAll(this.store.counted(this.config.get()));
            this.countedNow = counted;
        }
    }

    /**
     * Remove every lock and every failure of a name, at every address.
     *
     * @param name User name
     * @param actor Who unlocks
     * @return True when the name was locked somewhere
     */
    public boolean unlock(final String name, final String actor) {
        return this.unlock(name, null, actor);
    }

    /**
     * Remove the lock and the failures of a name at one address, or all of
     * them. Unlocking an address leaves the lock of every address in force,
     * and unlocking {@link FailedLoginStore#USER_WIDE} leaves the locks of
     * the addresses: it ends the lock of every address and the pause, and
     * starts the count towards that lock again, so the failures before it
     * at addresses that are not locked do not count towards it again
     * ({@link FailedLoginStore#unlockFullLock(String)}).
     *
     * @param name User name
     * @param address Address of the row to remove, as an admin names it:
     *  {@link FailedLoginStore#USER_WIDE} for the lock of every address, empty
     *  for the requests without an address; null for every row of the name
     * @param actor Who unlocks
     * @return True when what was removed held a lock
     */
    public boolean unlock(final String name, final String address, final String actor) {
        final LoginState was;
        final String row;
        if (address == null) {
            row = null;
            was = this.store.forget(name);
            this.release(name);
            this.count(name, false);
        } else {
            row = FailedLoginStore.rowOf(address);
            if (FailedLoginStore.USER_WIDE.equals(row)) {
                was = this.store.unlockFullLock(name);
            } else {
                was = this.store.forget(name, row);
            }
            this.mark(name, row, false);
            if (this.store.total(name).failures() == 0) {
                this.count(name, false);
            }
        }
        if (was.locked()) {
            FailedLogins.unlocked("admin", 1);
            final SignInFailures noted = this.report;
            if (noted != null) {
                noted.unlocked(name, Optional.ofNullable(row).orElse(""), actor);
            }
            final String what;
            if (row == null) {
                what = "User unlocked at every address, every count removed, by ";
            } else {
                what = "User unlocked " + FailedLogins.where(row) + " by ";
            }
            EcsLogger.info(FailedLogins.LOG)
                .message(what + actor)
                .eventCategory("authentication")
                .eventAction(FailedLogins.UNLOCK)
                .eventOutcome("success")
                .userContext(name)
                .field("log.source", "application")
                .log();
        }
        return was.locked();
    }

    /**
     * Remove the locks and the failures of every locked name.
     *
     * @param actor Who unlocks
     * @return The names that were locked
     */
    public List<String> unlockAll(final String actor) {
        final List<String> names = this.store.unlockAll();
        this.lockedNow = Map.of();
        for (final String name : names) {
            this.count(name, false);
            final SignInFailures noted = this.report;
            if (noted != null) {
                noted.unlocked(name, "", actor);
            }
        }
        if (!names.isEmpty()) {
            FailedLogins.unlocked("admin", names.size());
            EcsLogger.info(FailedLogins.LOG)
                .message(names.size() + " locked users unlocked at every address by " + actor)
                .eventCategory("authentication")
                .eventAction(FailedLogins.UNLOCK)
                .eventOutcome("success")
                .field("log.source", "application")
                .log();
        }
        return names;
    }

    /**
     * Refuse a login without a check: note on the thread why, for the
     * answer, and report it as refused.
     *
     * @param admission What applies to the login: delayed, paused or locked
     * @param name User name of the login
     */
    public void refuse(final Admission admission, final String name) {
        this.refuse(admission);
        final SignInFailures noted = this.report;
        if (noted != null) {
            if (admission.kind() == Admission.Kind.PAUSED) {
                final FailedLoginsConfig policy = this.config.get();
                final LoginState state = this.store.read(name, FailedLoginStore.USER_WIDE).state();
                noted.refusedPaused(
                    name, LoginSource.current(), state.unconfirmed(), state.pausedUntil(policy)
                );
            } else if (admission.kind() == Admission.Kind.LOCKED) {
                noted.refusedPassword(name, LoginSource.current(), FailedLogins.LOCKED);
            } else {
                noted.refusedPassword(name, LoginSource.current(), FailedLogins.DELAYED);
            }
        }
    }

    /**
     * Refuse the login being checked on this thread without checking it:
     * note why for the answer and the access record, and count it.
     *
     * @param admission Locked, delayed or paused
     */
    public void refuse(final Admission admission) {
        final AuthRefusal refusal;
        if (admission.kind() == Admission.Kind.LOCKED) {
            refusal = new AuthRefusal(
                FailedLogins.LOCKED, RsStatus.FORBIDDEN, 0L, "Account locked"
            );
        } else if (admission.kind() == Admission.Kind.PAUSED) {
            final long minutes = Math.max(1L, (admission.seconds() + 59L) / 60L);
            String unit = "minutes";
            if (minutes == 1L) {
                unit = "minute";
            }
            refusal = new AuthRefusal(
                FailedLogins.PAUSED, RsStatus.FORBIDDEN, admission.seconds(),
                String.format(
                    "Too many sign-ins without a confirmed second factor. Try again in %d %s.",
                    minutes, unit
                )
            );
        } else {
            refusal = new AuthRefusal(
                FailedLogins.DELAYED, RsStatus.FORBIDDEN, admission.seconds(),
                String.format(
                    "Too many failed logins. Try again in %d seconds.", admission.seconds()
                )
            );
        }
        refusal.note();
        if (MicrometerMetrics.isInitialized()) {
            MicrometerMetrics.getInstance().recordLoginRefused(refusal.reason());
        }
    }

    /**
     * Locks in force at a time of the store, oldest lock first.
     *
     * @param now Time of the store
     * @return Locks in force
     */
    private List<LockedName> lockedNames(final Instant now) {
        final FailedLoginsConfig policy = this.config.get();
        final List<LockedName> res = new ArrayList<>(16);
        for (final LockedName one : this.store.locked()) {
            final LoginState state =
                new LoginState(one.failures(), one.lastFailure(), one.lockedAt());
            if (!state.lockExpired(now, policy)) {
                res.add(one);
            }
        }
        return res;
    }

    /**
     * Remove the rows that no longer count, when the last purge of this node
     * is {@link #PURGE_EVERY} ago. The first load of a node only starts the
     * clock: the start of a node does not wait for a purge.
     *
     * @param now Time of the store
     */
    private void purge(final Instant now) {
        final Instant last = this.purged;
        if (last == null) {
            this.purged = now;
        } else if (!now.isBefore(last.plus(FailedLogins.PURGE_EVERY))) {
            this.purged = now;
            final FailedLoginsConfig policy = this.config.get();
            try {
                final FailedLoginStore.Purged purged =
                    this.store.purge(policy, FailedLogins.PURGE_BATCH);
                // A lock that ended by time is recorded when a login finds
                // it ended; its name may never come back.
                for (final FailedLoginStore.Purged.Ended lock : purged.ended()) {
                    FailedLogins.unlockedByTime(lock.name(), lock.address(), policy);
                }
                if (purged.rows() > 0) {
                    EcsLogger.info(FailedLogins.LOG)
                        .message(
                            purged.rows() + " rows of failed logins removed: no lock in force, no"
                                + " failure that counts (forget time " + policy.forgetAfterMinutes()
                                + " minutes) and no second factor within the pause"
                        )
                        .eventCategory("authentication")
                        .eventAction(FailedLogins.PURGE)
                        .eventOutcome("success")
                        .field("log.source", "application")
                        .log();
                }
            } catch (final RuntimeException err) {
                EcsLogger.warn(FailedLogins.LOG)
                    .message(
                        "Could not remove the failed logins that no longer count; the next try is"
                            + " in " + FailedLogins.PURGE_EVERY.toMinutes() + " minutes"
                    )
                    .eventCategory("authentication")
                    .eventAction(FailedLogins.PURGE)
                    .eventOutcome("failure")
                    .error(err)
                    .field("log.source", "application")
                    .log();
            }
        }
    }

    private static void unlocked(final String cause, final int count) {
        if (MicrometerMetrics.isInitialized()) {
            MicrometerMetrics.getInstance().recordAccountUnlock(cause, count);
        }
    }

    private static void lockRecorded() {
        if (MicrometerMetrics.isInitialized()) {
            MicrometerMetrics.getInstance().recordAccountLock();
        }
    }

    /**
     * Note and log a lock that ended by itself.
     *
     * @param name User name
     * @param row Address of the lock, {@link FailedLoginStore#USER_WIDE} for
     *  the lock of every address
     * @param policy Policy in force
     */
    private static void unlockedByTime(
        final String name, final String row, final FailedLoginsConfig policy
    ) {
        FailedLogins.unlocked("automatic", 1);
        EcsLogger.info(FailedLogins.LOG)
            .message(
                "User unlocked automatically " + FailedLogins.where(row) + ", "
                    + policy.unlockAfterMinutes() + " minutes after the lock"
            )
            .eventCategory("authentication")
            .eventAction(FailedLogins.UNLOCK)
            .eventOutcome("success")
            .userContext(name)
            .field("log.source", "application")
            .log();
    }

    /**
     * Where a lock holds, in words for a log message.
     *
     * @param row Address of the row
     * @return Words
     */
    private static String where(final String row) {
        final String res;
        if (FailedLoginStore.USER_WIDE.equals(row)) {
            res = "at every address";
        } else if (row.isEmpty()) {
            res = "for requests without a client address";
        } else {
            res = "at address " + row;
        }
        return res;
    }

    /**
     * The addresses a name is locked at.
     *
     * @param name User name
     * @return Addresses, empty when no lock of the name is in force
     */
    private Optional<Set<String>> locksOf(final String name) {
        final Map<String, Set<String>> now = this.lockedNow;
        return new FailedLoginStore.Counted(name).name().map(now::get);
    }

    /**
     * Note in memory whether a name has failed logins on record.
     *
     * @param name User name
     * @param failing Whether it has
     */
    private void count(final String name, final boolean failing) {
        new FailedLoginStore.Counted(name).name().ifPresent(
            counted -> {
                synchronized (this.countedLock) {
                    if (failing) {
                        this.countedNow.add(counted);
                    } else {
                        this.countedNow.remove(counted);
                    }
                }
            }
        );
    }

    /**
     * Note in memory whether a name is locked at an address.
     *
     * @param name User name
     * @param row Address of the lock, {@link FailedLoginStore#USER_WIDE} for
     *  the lock of every address
     * @param locked Whether the lock is in force now
     */
    private void mark(final String name, final String row, final boolean locked) {
        new FailedLoginStore.Counted(name).name().ifPresent(
            counted -> {
                synchronized (this) {
                    final Set<String> held = this.lockedNow.getOrDefault(counted, Set.of());
                    if (held.contains(row) != locked) {
                        final Map<String, Set<String>> next = new HashMap<>(this.lockedNow);
                        final Set<String> at = new HashSet<>(held);
                        if (locked) {
                            at.add(row);
                        } else {
                            at.remove(row);
                        }
                        if (at.isEmpty()) {
                            next.remove(counted);
                        } else {
                            next.put(counted, at);
                        }
                        this.lockedNow = FailedLogins.frozen(next);
                    }
                }
            }
        );
    }

    /**
     * Note in memory that no lock of a name is in force.
     *
     * @param name User name
     */
    private void release(final String name) {
        new FailedLoginStore.Counted(name).name().ifPresent(
            counted -> {
                synchronized (this) {
                    if (this.lockedNow.containsKey(counted)) {
                        final Map<String, Set<String>> next = new HashMap<>(this.lockedNow);
                        next.remove(counted);
                        this.lockedNow = FailedLogins.frozen(next);
                    }
                }
            }
        );
    }

    /**
     * An unchangeable copy of locks.
     *
     * @param locks Names with the addresses each is locked at
     * @return Copy
     */
    private static Map<String, Set<String>> frozen(final Map<String, Set<String>> locks) {
        final Map<String, Set<String>> res = new HashMap<>(locks.size());
        for (final Map.Entry<String, Set<String>> one : locks.entrySet()) {
            res.put(one.getKey(), Set.copyOf(one.getValue()));
        }
        return Map.copyOf(res);
    }
}
