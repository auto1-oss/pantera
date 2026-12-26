# Failed Logins: Delay, Lock and Second-Factor Pause

> **Guide:** Admin Guide | **Section:** Failed Logins

Since 2.2.15 one policy decides on failed sign-ins, for every way of signing in: the sign-in form, the token API, `npm login`, and repository clients that send a password. It counts two kinds of failed sign-in apart:

- a **wrong password**, answered in two stages as JFrog Artifactory does: a short delay that grows with every failure, then an account lock;
- a sign-in whose password was right but whose **second factor was not confirmed** (an Okta push denied or not answered, a wrong code). It is never a wrong password: it never delays and never locks. After a limit, password sign-in of the user is **paused**, so that no further push reaches the user's phone.

During a delay, a pause or a lock Pantera checks nothing and asks no identity provider, so a tool that repeats a password cannot pile failed logins onto the user's directory account, and nobody can send push after push to the user's phone.

Every value is an admin setting: **System Settings → Failed logins**, or `GET`/`PUT /api/v1/admin/failed-logins-settings`. A change applies to the next login, on every node, without a restart.

---

## What Counts

| What happened | Counted as | Leads to |
|---------------|------------|----------|
| The identity provider rejected the password | failed login | delay, then lock |
| A rejected API key, when *Count rejected API keys* is on | failed login | delay, then lock |
| The password was right; the second factor was not confirmed: the push was denied or not answered, or the code was wrong (`second_factor_failed`) | unconfirmed second factor | pause of password sign-in |
| A repository client was asked for a second factor it cannot give (`mfa_required`) | nothing | -- |
| The directory account is locked or its password expired at the identity provider | nothing | -- |
| The identity provider cannot be reached or limits the rate (answered `503`, not `401`) | nothing | -- |
| A sign-in refused during a delay, a pause or a lock | nothing | -- |
| A sign-in request without a user name or a password (`400` on `POST /api/v1/auth/token`; Basic credentials without a `:` answered `401`) | nothing | -- |

- One count per user name and address serves the delay and the lock; the unconfirmed second factors have a count of their own. The name is counted in lower case and without surrounding spaces: `Alice@example.com` and `alice@example.com` are one account at a directory, and one count here.
- Failed logins are counted **per user name and client address** (since 2.2.21), so a user who mistypes at one address is delayed and locked there and keeps signing in from the others. A user who fails from several addresses is locked at every address; see [The Lock Per Address](#the-lock-per-address).
- A name **without a Pantera user** is counted too: a login that is checked with an identity provider is a failed login of the directory account behind it.
- A rejected API key counts whether a tool sends it as the password of a login or as a Bearer token (npm, for one, sends its stored key as a Bearer token), on repository requests and on the REST API. A key sent as a password counts for the name it was sent with; a Bearer token counts for the user it belongs to. A token this installation did not sign proves no owner and counts for nobody. A key is never delayed, since no identity provider is asked for it; once its user is locked it is not counted again, and with *A lock blocks every credential* on it is answered as the lock.
- The [Sign-in Failures Report](sign-in-failures.md) lists the rejected API keys with their owners whether they count or not. Before you turn *Count rejected API keys* on, clear the stale keys your users' tools still send: with the lock at 3, an IDE that holds an old key locks its owner with its first three requests, and again after every unlock.
- A successful password login forgets the failed logins of its own address and the unconfirmed second factors. The failed logins of other addresses keep counting for the delay and the lock there; those made before the success no longer count towards the [full lock](#the-lock-per-address), unless their address is locked. A lock stays, whether of another address or of every address. A request with a valid API key forgets nothing: a running build would otherwise keep clearing the count of an attack on its user.
- While a name has a lock in force or failures that still count (those that count towards the [full lock](#the-lock-per-address): the last 24 hours with *Forget failures after* at 0, else not yet forgotten, and later than the start of its count), its logins are not answered from the credential cache: each is checked, so that the right password does forget the failures of its address and starts the count towards the full lock again. A stray failure at an address the user never comes back to stops this once it is that old; a login answered from the credential cache clears nothing. A node learns of a failure counted on another node within 15 seconds.

Logins of one user are checked one at a time on a node. Guesses sent at once therefore reach the identity provider no more often than the lock limit allows. Repository requests that wait behind one with the same password take its answer when it was accepted, so a build that opens many connections with one right password asks the provider once. A sign-in on the sign-in form or the token API is never answered from a remembered login and never remembered: a person signs in there, and the identity provider asks for the second factor every time.

---

## The Policy

| Setting | Key | Values | Default |
|---------|-----|--------|---------|
| **Wrong password** | | | |
| Delay logins from failed login number | `failed_logins_delay_from_failure` | 0 (no delay) to 100 | `2` |
| First delay | `failed_logins_first_delay_seconds` | 1 to 60 seconds | `1` |
| Longest delay | `failed_logins_max_delay_seconds` | 1 to 3600 seconds | `60` |
| Lock after failed logins | `failed_logins_lock_after` | 0 (no lock) to 100 | `3` |
| Unlock automatically after | `failed_logins_unlock_after_minutes` | 0 (only an admin unlocks) to 1440 minutes | `0` |
| Forget failures after | `failed_logins_forget_after_minutes` | 0 (never) to 43200 minutes | `0` |
| Count rejected API keys | `failed_logins_count_rejected_keys` | `true` / `false` | `false` |
| **Second factor not confirmed** | | | |
| Pause after unconfirmed sign-ins | `failed_logins_second_factor_limit` | 0 (no pause) to 100 | `5` |
| Pause | `failed_logins_second_factor_pause_minutes` | 1 to 1440 minutes | `15` |
| **Lock scope** | | | |
| A lock blocks every credential | `failed_logins_lock_all_credentials` | `true` / `false` | `true` |
| Lock the user everywhere | `failed_logins_full_lock_enabled` | `true` / `false` | `true` |
| After failures from this many addresses | `failed_logins_full_lock_addresses` | 2 to 100 | `3` |

Each key also has an environment variable, `PANTERA_<KEY IN UPPER CASE>`, that is used when the database has no row for it.

**The delay.** From the configured failure on, logins for that user are refused for `first delay × failures²` seconds, up to the longest delay. With the defaults that is 4 seconds after the second failure. With the lock switched off it goes on: 9 seconds after the third failure, 60 from the eighth on.

**The lock.** The failure that reaches the limit locks the user at the client address the failures came from (see [The Lock Per Address](#the-lock-per-address)). The lock ends when an admin unlocks the user, when the automatic unlock time has passed (if one is set), or when the lock is switched off: setting the limit to 0 unlocks every locked user within 15 seconds.

**Forget failures after.** With 0, the failures of an address count towards its lock until a successful password login from that address or an unlock, however far apart they are, and towards the [full lock](#the-lock-per-address) only the failures of the last 24 hours that came after the user's last successful password login count, and every locked address. Three mistyped passwords spread over months at one address then lock a user there who normally signs in with an identity provider's button and never resets the count. Set a time to count only failures that follow each other: a failure that comes later than that after the previous one starts a new count, and an address whose last failure is older than that no longer counts towards the full lock. We recommend `1440` (one day): a stray typo is forgotten after a day, the full lock behaves as with 0, and, with the lock at 3, a guesser still gets no more than two passwords a day at one address before it is locked there, however often the user signs in from other addresses. A shorter time, such as 30 minutes, lets a guesser who waits it out between tries go on without a lock. The time ends no lock.

**The pause.** Unconfirmed second factors count while each comes within the pause time of the previous one; one that comes later starts a new count. The one that reaches the limit pauses password sign-in of the user for the pause time. During the pause no password is checked and no push is sent; the pause ends by itself, and so does the count. With the defaults, five pushes the user did not approve, each within 15 minutes of the previous one, pause password sign-in for 15 minutes.

The pause does not lock and does not delay: the password was right, so it is the user who missed the push, or someone who knows the password. In the second case the user should change the password: the pause is a log record (`sign_in_pause`) and a line in the Sign-in failures report, where you can see it.

---

## The Lock Per Address

From 2.2.21 the count, the delay and the lock belong to a user name **and a client address**. The delay and the lock at one address leave the user's sign-in from other addresses alone, so a build agent that repeats a stale password cannot lock a person out at their own desk.

**The full lock.** With *Lock the user everywhere* on (the default), a user who has failed logins from *After failures from this many addresses* distinct addresses (default 3) is locked at **every** address: that is the defence against a guess spread over addresses. An address that is locked counts as long as its lock is in force, so a guesser who moves to a new address after each lock still reaches the full lock, however often the user signs in meanwhile. Another address counts while its last failure is recent: later than the start of the count (the user's last successful password login, or the last unlock of the full lock), and within the last 24 hours with *Forget failures after* at 0, else not yet forgotten by that time. With *Unlock automatically after* at 0 (the default) a locked address keeps counting until an administrator unlocks it, however old its lock: a forgotten lock and one mistyped password at each of two other addresses lock the user everywhere. Clear stale address locks on the *Sign-in failures* page, or set an automatic unlock time. The full lock is one more row of the user, with the address `*`. It ends like any lock: an administrator unlocks the user, or the automatic unlock time passes, and an expired full lock forgets the failures of the name.

- Switching *Lock the user everywhere* off does not unlock users who are already locked everywhere: unlock them, or wait for the unlock time. The lock of an address stays a lock of that address.
- Requests whose client address is unknown (an unknown peer) share one bucket. It locks like an address, but it never counts towards the full lock.
- A successful password sign-in at one address clears the failures of that address and starts the count towards the full lock again: at every other address that is not locked, the failures before it no longer count towards the full lock, so typos between sign-ins never add up to one. Their counts stay, and with them the delay and the lock of each address: a build that signs in every few seconds does not reset the count of a guesser at another address. A success ends no lock: the lock of another address and the full lock stay. The start of the count is kept on the row `*` of the user.
- Unlocking only the full lock (the REST call with `address=*`) ends it and the pause, and starts the count towards it again: the failures from before the unlock at addresses that are not locked do not count again. The rows of the single addresses keep their counts and locks, and a lock still in force counts, so the next failures from new addresses can set the full lock again. **Unlock user** in the UI, and the REST call without `address`, clear every row of the name.
- In the [Sign-in Failures Report](sign-in-failures.md) `locked` and the delay belong to the line's address; the failure count and `locked_at` are the user's.

**The client address** is the connection's source on a listener with `proxy_protocol` on. Otherwise, when `trust_forwarded_headers` is on, it is the right-most `X-Forwarded-For` entry, else `X-Real-IP`, else the TCP peer; with it off, the TCP peer.

**Upgrading to 2.2.21.** Locks set before the upgrade become locks at every address (full locks) until an administrator unlocks them or the unlock time passes. With several nodes, the first 2.2.21 node migrates the database (`V154` changes the key of `login_failures`, `V157` adds `full_lock_count_start`, the start of the count towards the full lock): nodes still on 2.2.20 cannot record failed logins after that, so replace all nodes in one rollout. Behind a reverse proxy, check how the client address is taken before you upgrade: with `trust_forwarded_headers` off (the default) and no `proxy_protocol`, the address is the TCP peer, so every request seems to come from the proxy. Access logs, the sign-in failures report and the lock per address then see the proxy's address: the failed logins of a user from every machine behind it count at that one address, and a lock there stops the user on all of them. Turn on `trust_forwarded_headers` when the proxy overwrites `X-Forwarded-For`, or `proxy_protocol` when the load balancer sends the PROXY protocol.

---

## What a Delay, a Pause and a Lock Do

| State | Answer | Code | Reason on the access record |
|-------|--------|------|-----------------------------|
| Logins delayed | `403` with `Retry-After` and "Too many failed logins. Try again in N seconds." | `LOGIN_DELAYED` | `login_delayed` |
| Sign-in paused | `403` with `Retry-After` and "Too many sign-ins without a confirmed second factor. Try again in N minutes." | `SIGN_IN_PAUSED` | `sign_in_paused` |
| User locked | `403` with "Account locked" | `ACCOUNT_LOCKED` | `account_locked` |

All three answers are `403`, as in JFrog Artifactory. A client tells them apart by the `Retry-After` header, which a lock does not carry, and by the text; the sign-in form and the management API also carry the codes. A second factor that was not confirmed is itself answered with the one generic "Sign-in failed": the answer never says that the password was right.

The pause covers password sign-in only. API keys, open UI sessions and a sign-in through an identity provider's button keep working.

With *A lock blocks every credential* on, a locked user can do nothing in Pantera: password logins, API keys (as a password or as a Bearer token), open UI sessions and a sign-in through an identity provider's button are all refused. The sign-in form and the management API answer `403` with the code `ACCOUNT_LOCKED`.

With it off, only the user's password sign-in is locked; API keys, sessions and the provider's button keep working.

A user who is signed in to the UI when the lock comes is signed out with the next request, and the sign-in page says that the account is locked.

**Think about service accounts.** Anyone who can reach Pantera and knows a user name can lock it with wrong passwords, and with every credential blocked that also stops the builds that use the account's API key. Choose an automatic unlock time, or limit the lock to passwords, if that is not acceptable for your installation.

---

## Unlocking

- **UI:** *Users* shows a **Locked** tag and an **Unlock** action per user, a **Locked only** filter and **Unlock all**. A user's page has a **Failed logins** panel with the count, the lock and where the last failed login came from, and **Unlock** (or **Clear failed logins** for a user who is not locked). The *Sign-in failures* page lists every lock at its top, one row per name and client address, also for names that have no Pantera user. A lock at every address carries the tag **All addresses** and its action is **Unlock user**, which clears every row of the name; **Unlock** on the row of an address clears that address only. **Unlock all** clears every lock; the *Failed logins* card in System Settings holds the policy only and links there. The **Locked only** filter reads the user list in pages and covers the first 2,000 users; the list of the Sign-in failures page has no such limit.
- **API:** `POST /api/v1/users/:name/unlock` (optional `address` query parameter; without it every row of the name is unlocked) and `POST /api/v1/users/unlock-all`. `GET /api/v1/locked-users` lists the locks, one item per name and address, with the client program and sign-in path of the last failed login. Unlocking needs the permission to enable or disable a user.
- **Without a login,** for the case that every administrator is locked: remove the row in the database. Every node picks the change up within 15 seconds; no restart is needed.

```sql
-- one user, every address (the name in lower case)
DELETE FROM login_failures WHERE username = 'alice@example.com';

-- every locked user
DELETE FROM login_failures WHERE locked_at IS NOT NULL;
```

An unlock, and **Clear failed logins**, set the user's counts back to zero and end a pause.

---

## Several Nodes

The counts, the pauses and the locks are in the database (`login_failures`), so all nodes count the same failures and a restart forgets none. Password logins read the database on every attempt. The check that stops a locked user's API key or session answers from memory; a node learns of a lock or an unlock made elsewhere within 15 seconds.

Every 5 minutes at most, each node removes rows that hold nothing that counts any more, up to 1000 a time, the oldest failure first: the row of an address without a lock whose last failure is older than *Forget failures after*; the row of an address whose lock has ended by time, once its last failure no longer counts towards the [full lock](#the-lock-per-address) (older than *Forget failures after*, or than a day with 0), since the next login from that address would remove it anyway; then the row of a user that has no other row left, no lock in force and no unconfirmed second factor within the pause time. A lock in force is never removed, whether it ends by time or only when an admin unlocks it, and a name that fails again starts with the count it would have had anyway. A lock that has ended by time and goes this way is logged and counted as an automatic unlock (`account_unlock`), as when a login finds it ended. With *Forget failures after* at 0 a failure without a lock is never forgotten, so its row stays until a successful login from that address or an unlock: set a time, such as the recommended `1440`, to keep the table to the names that failed recently. A run that removes rows logs one `INFO` record (`event.action: failed_logins_purge`); a run that fails logs a `WARN` with the same action, and the next one tries again.

Without a database the counts are kept in memory, per node, and do not survive a restart; the same removal keeps them small.

---

## Upgrading from 2.2.14 or Earlier

Before 2.2.15 the sign-in form had a limit of its own, **System Settings → Login Throttling** (`login_throttle_max_failures`, `login_throttle_window_seconds`, `PANTERA_LOGIN_THROTTLE_*`, `/api/v1/admin/login-throttle-settings`): attempts per user and client address, kept in the memory of each node, for the form only. It is gone. Wrong passwords are counted by the delay and the lock above, on every node and every way of signing in; the one thing it did beyond them, limiting sign-ins whose second factor is not confirmed, is the pause. The upgrade (migration `V153`) removes the old settings and sets the pause to its defaults, 5 unconfirmed sign-ins and 15 minutes, which match the old limit's defaults. Remove `PANTERA_LOGIN_THROTTLE_*` from your deployment; they are no longer read.

---

## Monitoring

| Metric | Labels | Meaning |
|--------|--------|---------|
| `pantera_auth_login_refused_total` | `reason` (`login_delayed`, `sign_in_paused`, `account_locked`, `sign_in_busy`) | Logins refused without a check |
| `pantera_auth_account_locks_total` | -- | Locks set after failed logins, of an address or of every address |
| `pantera_auth_account_unlocks_total` | `cause` (`admin`, `automatic`, `lock_off`) | Locks that ended |
| `pantera_auth_second_factor_failures_total` | -- | Sign-ins whose password was right but whose second factor was not confirmed |
| `pantera_auth_sign_in_pauses_total` | -- | Pauses of password sign-in after unconfirmed second factors |
| `pantera_auth_provider_checks_total` | `provider`, `outcome` | Passwords sent to an identity provider; see [Authentication](authentication.md#which-credentials-reach-an-identity-provider) |

The **Pantera - Sign-in** dashboard charts them. Every lock, unlock and pause is also a log record (`event.action` `account_lock` / `account_full_lock` / `account_unlock` / `sign_in_pause`, with the user and, for an unlock, who did it and the address). `account_full_lock` is the lock of a user at every address; its details also report `fully_locked` where the failed logins of a user are read.

---

## Related Pages

- [Sign-in Failures Report](sign-in-failures.md) -- who fails to sign in, with what, and from where.
- [Authentication](authentication.md)
- [Logging](logging.md)
- [Monitoring](monitoring.md)
- [Configuration Reference](../configuration-reference.md)
- [REST API Reference](../rest-api-reference.md)
