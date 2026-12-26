# PGP Keyring

> **Guide:** Admin Guide | **Section:** PGP Keyring

Pantera checks the detached PGP signatures of Terraform providers, HashiCorp releases and, on Maven and Gradle repositories with `verifyPgp: true`, Maven artifacts against public keys you trust. The keys are managed on the **PGP Keyring** page of the admin UI (sidebar, admin block; administrators only) or with the [REST API](../rest-api-reference.md#14-admin-pgp-keyring). This page explains the model; the API reference lists the routes.

---

## Scopes

A key is trusted for one **scope**, never globally:

| Scope | Verifies |
|-------|----------|
| `maven` | The `.asc`/`.sig` signatures of Maven and Gradle repositories with `verifyPgp: true`, hosted uploads and proxy fetches alike. Only an admin adds a key here: nothing is pinned on first use, so a scope without a trusted key verifies no artifact: hosted uploads stay quarantined, and proxied artifacts are not kept in the cache (see [Maven repositories](../user-guide/repositories/maven.md)). |
| `terraform:<registry host>/<namespace>` | Packages of one namespace of one Terraform registry, e.g. `terraform:registry.example.com/example`. |

Scope names are lower case; any spelling you type is stored in lower case. A blank scope is refused. Keys of one scope never verify packages of another, so a key trusted for one publisher cannot vouch for a different publisher on the same registry.

## Pin on first use

A Terraform namespace has no key until a package of it is fetched. The first key the registry advertises for the namespace is **pinned on first use**: it becomes `trusted` (the page shows it as added by **Automatic**; the API says `first-use`) and verifies everything after it.

HashiCorp's releases under `/releases/` of a `terraform-proxy` repository (`terraform`, `consul`, `vault`, ...) are checked against the trusted keys of `terraform:registry.terraform.io/hashicorp`, the scope of HashiCorp's providers, whatever the repository's remote is. A `/releases/` request only reads that scope: it never offers, pins or stores a pending key, because releases.hashicorp.com advertises none. A key pinned on first use by a `hashicorp/*` provider download therefore also covers releases, but only on a repository whose remote is `registry.terraform.io`: on a `registry.opentofu.org` repository the download pins `terraform:registry.opentofu.org/hashicorp`, so an OpenTofu-only installation must pre-seed `terraform:registry.terraform.io/hashicorp` for `/releases/`. With no trusted key in the scope, every file of `/releases/` that is not cached yet is refused with `403 untrusted_key` until an admin pre-seeds the key or a provider pins it.

The risk: the first key wins. Whoever the registry (or someone between Pantera and the registry) names first is trusted from then on. Pre-seed the keys of publishers you rely on (see [Pre-seeding](#pre-seeding-a-publishers-key)) so the first fetch is checked against a key you chose.

A key that verifies nothing is never pinned (see [Unusable keys](#unusable-keys)).

## Pending keys and approval

Once a namespace has a trusted key, a different key offered for it is not trusted. It is stored `pending` and appears in **Waiting for approval**, with what asked for it (`requested_for`, e.g. `registry.example.com/example/thing 1.2.3`). Packages it signed are refused until an admin decides:

- **Approve** trusts the key. The scope then has two trusted keys; either verifies.
- **Reject** deletes it.

Approve only after you have checked the key with the publisher. A publisher that rotates its key shows up this way.

## When a key is offered again

A key Pantera already stores is refreshed when it is offered again, by a fetch or by an admin. A fetch leaves its state as it is (a `pending` key stays pending); **Add key** trusts it, unless the refreshed key verifies nothing, when it too keeps its state. The stored copy takes what the new copy adds that its **primary key** signed: a later expiry, a new signing subkey, a new user id, a revocation of a user id, or a revocation of the key. Revocations of the key made by its designated revokers are taken too (see [Key validity](#key-validity-as-gnupg-applies-it)). Everything else is dropped: certifications made by other keys, user attributes, and anything the primary key did not sign. A key takes at most **64 KiB** as given and as stored; an offer that would make the stored key larger is not joined, the stored copy is kept and the event is logged. Export a large key without other people's certifications:

```bash
gpg --export --armor --export-options export-minimal <key id>
```

How a revocation reaches a key Pantera stores:

- **Add key** (or `POST /api/v1/admin/pgp-keys`) with the publisher's current copy. When the scope holds the key (same fingerprint), the copy is joined with the stored one even when the copy verifies nothing: the stored key takes the revocation, keeps its state and verifies nothing from then on. The answer is `409 pgp_key_unusable`, with a message that the scope holds the key and its stored copy took the revocations; the page shows it, and the change is audited (`PGP_KEY_ADD`, `verifies: false`) and logged (`INFO`, `event.action: pgp_key_refresh`). A copy that may sign gets the same answer when the stored copy carries a revocation: the revocation is kept. When the key ends up verifying nothing, the old rows of the key go with it, as **Remove** takes them (rows under the id of one of its subkeys; see [Maven keys from 2.2.20 or a 2.3.0 pre-release](#maven-keys-from-2220-or-a-230-pre-release)): no row keeps trusting a subkey of the revoked key. A key the scope holds only in such rows is stored under its own id with the revocation. The answer ends with the old rows dropped ("The old rows of its keys are dropped: ..."), the audit lists them (`dropped`) and an `INFO` log names them (`event.action: pgp_key_drop`). A copy that may sign and revokes a subkey (the primary key stays valid) drops in the same way the old rows under that subkey's id, so none keeps trusting the revoked subkey; the answer stays `201` and lists them (`dropped`), as do the audit and the log. The old rows of a key are those whose block holds it (same fingerprint): a key that binds another publisher's subkey does not take that publisher's old row under the subkey's id, and the other key's rows do not count when Pantera tells whether the key verifies. An add never lets a revoked key verify: when that drop, or the join over a row that holds several keys, would take out the only key of a designated revoker the scope holds, nothing is changed and the answer is `409 pgp_key_unusable`, naming the rows to drop first (see [A change never lets a revoked key verify](#a-change-never-lets-a-revoked-key-verify)). A copy that verifies nothing of a key the scope does not hold is not added (`409 pgp_key_unusable`, "is not added").
- **A fetch** (a `terraform:` scope; a Maven fetch offers no key) offers the registry's copy of a key only when no trusted key of the scope verifies the package's signature: the stored copy had expired when the signature was made, or the package is signed with a subkey the stored copy lacks. The registry's copy of a trusted key is then offered even when it is revoked, the stored key takes the revocation, and the package is refused. While the stored key verifies the signature, a fetch does not read the registry's copy, so a revocation the publisher made since reaches Pantera only when you add the key again.

## Key validity, as GnuPG applies it

A trusted key verifies a package when GnuPG 2.4 counts the key valid at the time the package's signature was made, with what Pantera stores of the key now: expiry is judged at the signature's time, while a revocation (of the key, of its user ids, or by a designated revoker) counts for every signature, older ones too. Pantera applies GnuPG's rules:

- **Expiry.** A key is valid up to and including the second its expiry names, and expired from the next second (GnuPG compares `key_expire >= curtime`). The time the package's signature was made decides, never the time Pantera checks it: a package signed while the key was valid stays valid.
- **A subkey ends with its primary key.** A signing subkey is valid only while its primary key is. Once the primary key has expired, the subkey verifies nothing, whatever its own expiry says, and a revoked primary key leaves no subkey that verifies. When the publisher extends the primary key's expiry and the new copy reaches Pantera, the subkey verifies again, up to its own expiry.
- **A key needs a valid user id.** A user id is valid when the primary key certified it and did not revoke it since: a user id whose newest self-signature is a revocation is revoked, and a later certification makes it valid again. A key whose every user id is revoked, or that has none, verifies nothing, nor do its subkeys. The certification of a revoked user id no longer lets the primary key sign or extends its expiry. Revocations of user ids are stored with the key.
- **Designated revokers.** A key can name other keys its designated revokers (`gpg --edit-key <key id>`, then `addrevoker`). A revocation of the key made by a designated revoker revokes it when it verifies with the revoker's key, taken from the same armored block or from any key stored in the same scope, `trusted` or `pending`. As in GnuPG, the revoker's key must carry a valid self-signature and be older than the revocation; a revoker whose own key is revoked or expired still revokes.
- **Signing subkeys need their back-signature** (see [below](#signing-subkeys-need-their-back-signature)).

A revocation by a designated revoker whose key the scope does not hold cannot be verified. Pantera keeps it with the key and ignores it, as GnuPG does, and logs a `WARN` when the key is stored: `event.action: pgp_key_revocation`, `event.outcome: failure`, `event.reason: revocation_key_missing`, with the scope, the key and the revoker's fingerprint. The key may be revoked: ask the publisher, and once they confirm the revocation, drop the revoked key. Do not add the revoker's key only to make the revocation count. Every key an admin adds is `trusted`, so the revoker's key would verify every package of the scope too (for `maven`, every artifact of every Maven and Gradle repository with `verifyPgp: true`). As in GnuPG, the revocation counts only while the revoker's key is in the scope, so dropping that key later is refused while the revoked key has trusted rows (pending rows do not count): drop the revoked key first (see [A change never lets a revoked key verify](#a-change-never-lets-a-revoked-key-verify)). Add the revoker's key only when it is meant to sign packages of the scope as well. A key keeps at most eight such revocations: nobody can tell one that verifies from one that does not without the revoker's key, so a copy of the key cannot grow the stored one with more.

Where Pantera differs from GnuPG:

- **Every user id revoked** (stricter). GnuPG still checks the signatures of a key whose every user id is revoked (it shows the key with no validity); Pantera refuses them. A key you trust explicitly is the only trust Pantera has, so a key whose owner withdrew every identity is not trusted.
- **A certification and a revocation of a user id in the same second** (stricter). GnuPG takes the one stored later in the key; Pantera takes the revocation.
- **A newer certification of a revoked user id** (stricter). GnuPG reads no key flags or expiry from a revoked user id. Pantera also reads the newest certification of a revoked user id and keeps the narrower key flags and the earlier expiry of the two, so it can make the key verify less, never more.
- **A subkey created in the second its primary key expires** (stricter). GnuPG lets it verify a signature made in that second; Pantera gives it no time to verify anything.
- **More than eight revocations by designated revokers** (looser). Pantera keeps the first eight, those of the stored copy before those a later copy adds, and drops the rest; GnuPG keeps them all. A revocation past the eighth that GnuPG would apply is lost, and the key stays valid in Pantera.

Keys stored before these rules keep what they were stored with. Old rows, added by hand on 2.2.20 or stored by a 2.3.0 pre-release (see [Maven keys from 2.2.20 or a 2.3.0 pre-release](#maven-keys-from-2220-or-a-230-pre-release)), are read with these rules as they are stored. A key stored by a build that dropped the revocations of its user ids, or those of its designated revokers, stays as stored and verifies as it did. Adding the publisher's current copy with **Add key** brings the revocations back and applies the rules, even when that copy verifies nothing, and drops the old rows of a key that then verifies nothing, or of a subkey it revoked (see [When a key is offered again](#when-a-key-is-offered-again)). For a `terraform:` key a fetch does so only when the stored key no longer verifies the package's signature; nothing offers a `maven` key, where every old row is. Do not wait for a fetch. None of these rules makes a key valid that was refused before.

## Unusable keys

A key is **unusable** when its primary key is revoked (by itself, or by a designated revoker whose key the scope holds), when it has no valid user id, or when neither the primary key nor any subkey may sign data. An unusable key is never pinned on first use: it is stored `pending` and logged. Approving it is refused with `409 pgp_key_unusable`, and so is adding it with **Add key** to a scope that does not hold it; the page says so. Adding an unusable copy of a key the scope holds joins it with the stored copy, which then verifies nothing (see [When a key is offered again](#when-a-key-is-offered-again)). Ask the publisher for a current key.

## Signing subkeys need their back-signature

Since 2.2.21 a subkey that may sign verifies a package only when its binding carries the subkey's **back-signature**: a signature the subkey makes over the primary key (an embedded primary key binding signature, RFC 4880 §5.2.1). The binding alone is made by the primary key, so anyone can bind another publisher's public signing subkey to a key of their own; only the back-signature shows the subkey belongs there. A subkey for encryption only needs none, and neither does a subkey bound with no key flags whose algorithm cannot sign (ElGamal, ECDH, X25519), as old keys bind their encryption subkeys. GnuPG writes back-signatures for the signing subkeys it creates and refuses a signing subkey without one; the keys of HashiCorp, OpenTofu and the Apache Commons KEYS checked for this release all carry them.

What you see when a stored key has a signing subkey without its back-signature:

- The key stays in the scope with its state. Its primary key, and every subkey with a back-signature, still verify. The subkey without one verifies nothing: a package signed with it is refused as signed by an unknown key.
- The log has one `WARN` per node and process for that key and those subkeys, when the scope is first read: `event.action: pgp_key_read`, `event.outcome: failure`, `event.reason: subkey_not_cross_certified`, with the scope, the key id and the ids of the subkeys left out.
- A new key whose only signing key is such a subkey is unusable (see above): it is not pinned, and **Add key** or approval is refused with `409 pgp_key_unusable`.

What to do: exporting the key again does not help, because `gpg --export` never creates a back-signature; only the subkey's own private key can make one. The owner of the private subkey adds it, then exports the key, and you add the export again with **Add key** in the same scope. The new copy is joined with the stored one, and the subkey verifies again.

```bash
gpg --edit-key <key id>
gpg> cross-certify
gpg> save
gpg --export --armor --export-options export-minimal <key id>
```

When the key is the publisher's, ask the publisher to cross-certify the subkey and publish the key again. A subkey whose binding gpg reports as not cross-certified (`gpg --check-signatures <key id>`) was never the publisher's to bind: drop the key or keep it without that subkey.

## Packages without a signature

A scope expects a signature by default. When a package without one is requested, the scope is listed in **Waiting for approval** with a mark `unsigned_waiting`, and the request is refused. Two choices:

- **Allow unsigned** (`unsigned_allowed`): packages of the scope without a signature are accepted. A package that carries a signature is still verified against the keys of the scope, as long as there is a key to check it with: when the registry names no key for the namespace and the scope trusts none, the package is treated as unsigned and accepted, and its signature file is stored without being checked.
- **Dismiss**, or later **Require signature** under **Unsigned packages allowed** (`none`): removes the mark; a signature is expected again.

The page asks you to confirm the mark. **Dismiss** only clears it: the scope is listed again on the next request for a package without a signature.

Mark a scope only for a namespace whose publisher does not sign its packages. Use `PUT /api/v1/admin/pgp-scopes/mark` for the same from a script.

## Dropping a leaked key

To replace a key that leaked or was revoked:

1. **Add key** (or approve the pending key) for the replacement, in the same scope.
2. **Remove** the leaked key.

Do it in this order. In a `terraform:` scope, dropping the **last trusted key** is refused by the API with `409 last_trusted_key`. The page then asks you to confirm: without a trusted key the scope is pinned on first use again, and the next key the registry advertises would be trusted automatically. Confirm only to re-pin on purpose; the page then repeats the call with `force=true`. The check and the drop run under one lock of the scope, so two drops sent at the same moment cannot both remove the last trusted key. In `maven` nothing is pinned on first use, so the last key is dropped without the confirmation. Dropping the last key of `terraform:registry.terraform.io/hashicorp` also leaves releases that are not cached yet refused until a key is trusted again. A drop that would let a revoked key verify is refused in any scope, with `force=true` too (see below).

## A change never lets a revoked key verify

A key is revoked when a revocation of its primary key verifies: one it made itself, or one by a designated revoker whose key the scope holds (see [Key validity](#key-validity-as-gnupg-applies-it)). **Add key** and **Remove** never let a revoked key verify, by its primary key or by a subkey: a key revoked in the scope verifies nothing after the change that it did not verify before, and a key the added copy revokes verifies nothing at all. A change that would is refused, and nothing is changed or audited. That happens when the change takes out the only key of a designated revoker the scope holds while a key it revoked has trusted rows (pending rows do not count):

- **Remove** of the revoker's key, or of a key whose old rows hold it (see [Maven keys from 2.2.20 or a 2.3.0 pre-release](#maven-keys-from-2220-or-a-230-pre-release)), answers `409 CONFLICT`; the page shows the message.
- **Add key** answers `409 pgp_key_unusable` when the old rows it would drop hold it, or when the key's own row holds it beside the key: Add key keeps the added key alone in its row.

The message names the revoked keys that would verify and the rows to drop first, in this order ("Drop their rows first, in this order: ..."). These rows hold the revoked keys, so dropping them takes trust away. The order is one in which each drop goes through where one exists: a key's rows come before a row that holds its revoker. A named drop can itself be refused (`409 CONFLICT`, or `409 last_trusted_key` in a `terraform:` scope without `force=true`), and its message names what to drop first. With them gone, the change is no longer refused. When the refused change was adding a revoked copy of a key, dropping the rows named is what stops the key from verifying. Do not add that copy again afterwards: without its revoker's key in the scope, the revocation cannot be verified, and the copy would be added `trusted` (with the `revocation_key_missing` warning).

## Maven keys from 2.2.20 or a 2.3.0 pre-release

Two older versions stored Maven keys in other shapes. 2.2.20 had no admin API for keys: Maven keys were inserted into the `pgp_keyring` table by hand, a row per key id. A 2.3.0 pre-release stored an uploaded key once per key and once per subkey. Either way a row could hold a whole exported or uploaded block, with several keys or a key with its subkeys, so one key can show as several rows, one with a subkey's id. The upgrade keeps these rows as trusted keys of `maven`. Each row trusts only the key it is keyed by: a primary key's row trusts that key with its subkeys, a subkey's row trusts that subkey alone, and no row trusts another key of the same block. A row whose `key_id_hex` is not 16 upper-case hex digits trusts nothing, as before, and is logged (`pgp_key_read`).

A primary key's row trusts all of that key's subkeys. If you deleted the row of a subkey, by hand on 2.2.20 or on the pre-release, to stop trusting that subkey while its primary key's row stayed, the subkey is trusted again after the upgrade. Check such keys: drop them, then add them again without that subkey.

**Remove** also deletes the rows of this old shape (a block of several keys, or a row under a subkey's id) that share a key or subkey with the dropped key and whose block holds a key the dropped row stands for (same fingerprint): dropping a primary key's row also drops the rows of its subkeys, and dropping a subkey's row also drops its primary key's row. Two rows that each hold one key under its own id, as every row added since the upgrade does, never drop each other, so a drop in a `terraform:` scope removes only the named key. The `PGP_KEY_DROP` audit lists every row removed (`dropped`). **Add key** over an old row that holds several keys keeps the added key alone. **Add key** of a copy after which the key verifies nothing (a revoked copy) drops the old rows of that key as **Remove** would, and a copy that revokes a subkey drops the old rows under that subkey's id, so the revocation reaches every row that trusted the key or the subkey. A drop or an add that would take out the only key of a designated revoker the scope holds, while a key it revoked has rows, changes nothing (see [A change never lets a revoked key verify](#a-change-never-lets-a-revoked-key-verify)). To tidy such a key, drop it and add it again with **Add key**.

## Pre-seeding a publisher's key

To make the first fetch of a namespace verify against a key you chose, add the key before first use:

1. Get the publisher's public signing key from the publisher, over a channel you trust, and compare its fingerprint with the one the publisher publishes.
2. On the PGP Keyring page choose **Add key**. For a Terraform namespace pick **Terraform provider** and enter the registry and namespace (for HashiCorp's providers `registry.terraform.io/hashicorp`, the scope `terraform:registry.terraform.io/hashicorp`); for Maven pick **Maven**. Paste the armored key and save.
3. Check the key under **Trusted keys**: its fingerprint must match the one you compared.

HashiCorp's releases under `/releases/` use the same scope, `terraform:registry.terraform.io/hashicorp`: one key there serves HashiCorp's providers and its releases, and releases are refused until the scope holds a trusted key.

```bash
jq -n --arg key "$(cat hashicorp-public-key.asc)" --arg scope "terraform:registry.terraform.io/hashicorp" \
  '{scope: $scope, public_key_armored: $key, description: "HashiCorp release signing key"}' \
| curl -X POST http://localhost:8086/api/v1/admin/pgp-keys \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" -d @-
```

The key must be one OpenPGP v4 public key (a primary key with its subkeys), at most 64 KiB.

## How changes spread

A change applies at once on the node that served it and is announced to the other nodes over Valkey; without Valkey, or when a node misses the announcement, the other nodes read it within 30 seconds. Every add, approval, drop and mark is logged and audited (`PGP_KEY_ADD`, `PGP_KEY_APPROVE`, `PGP_KEY_DROP`, `PGP_SCOPE_MARK`), and so is a key a fetch pinned on first use or left pending for an admin (`PGP_KEY_PINNED`, `PGP_KEY_PENDING`, with the actor `system`).
