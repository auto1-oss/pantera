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

A Terraform namespace has no key until a package of it is fetched. The first key the registry advertises for the namespace is **pinned on first use**: it becomes `trusted` (shown as added by `first-use`) and verifies everything after it.

HashiCorp's releases under `/releases/` of a `terraform-proxy` repository (`terraform`, `consul`, `vault`, ...) are checked against the trusted keys of `terraform:registry.terraform.io/hashicorp`, the scope of HashiCorp's providers, whatever the repository's remote is. A `/releases/` request only reads that scope: it never offers, pins or stores a pending key, because releases.hashicorp.com advertises none. A key pinned on first use by a `hashicorp/*` provider download therefore also covers releases, but only on a repository whose remote is `registry.terraform.io`: on a `registry.opentofu.org` repository the download pins `terraform:registry.opentofu.org/hashicorp`, so an OpenTofu-only installation must pre-seed `terraform:registry.terraform.io/hashicorp` for `/releases/`. With no trusted key in the scope, every file of `/releases/` that is not cached yet is refused with `403 untrusted_key` until an admin pre-seeds the key or a provider pins it.

The risk: the first key wins. Whoever the registry (or someone between Pantera and the registry) names first is trusted from then on. Pre-seed the keys of publishers you rely on (see [Pre-seeding](#pre-seeding-a-publishers-key)) so the first fetch is checked against a key you chose.

A key that verifies nothing is never pinned (see [Unusable keys](#unusable-keys)).

## Pending keys and approval

Once a namespace has a trusted key, a different key offered for it is not trusted. It is stored `pending` and appears in **Waiting for approval**, with what asked for it (`requested_for`, e.g. `registry.example.com/example/thing 1.2.3`). Packages it signed are refused until an admin decides:

- **Approve** trusts the key. The scope then has two trusted keys; either verifies.
- **Drop** deletes it.

Approve only after you have checked the key with the publisher. A publisher that rotates its key shows up this way.

## When a key is offered again

A key Pantera already stores is refreshed when it is offered again, by a fetch or by an admin. It keeps its state (a `pending` key stays pending) and takes what the new copy adds that its **primary key** signed: a later expiry, a new signing subkey, a new user id, or a revocation. Everything else is dropped: certifications made by other keys, user attributes, and anything the primary key did not sign. A key takes at most **64 KiB** as given and as stored; an offer that would make the stored key larger is not joined, the stored copy is kept and the event is logged. Export a large key without other people's certifications:

```bash
gpg --export --armor --export-options export-minimal <key id>
```

A revocation therefore reaches Pantera as soon as the publisher's updated key is offered, or you add it again.

## Unusable keys

A key is **unusable** when its primary key is revoked, or when neither the primary key nor any subkey may sign data. An unusable key is never pinned on first use: it is stored `pending` and logged. Approving it, or adding it with **Add key**, is refused with `409 pgp_key_unusable`, and the page says so. Ask the publisher for a current key.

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

- **Mark: no signature expected** (`unsigned_allowed`): packages of the scope without a signature are accepted. A package that carries a signature is still verified against the keys of the scope, as long as there is a key to check it with: when the registry names no key for the namespace and the scope trusts none, the package is treated as unsigned and accepted, and its signature file is stored without being checked.
- **Dismiss**, or later **Expect a signature** (`none`): removes the mark; a signature is expected again.

The page asks you to confirm the mark. **Dismiss** only clears it: the scope is listed again on the next request for a package without a signature.

Mark a scope only for a namespace whose publisher does not sign its packages. Use `PUT /api/v1/admin/pgp-scopes/mark` for the same from a script.

## Dropping a leaked key

To replace a key that leaked or was revoked:

1. **Add key** (or approve the pending key) for the replacement, in the same scope.
2. **Drop** the leaked key.

Do it in this order. In a `terraform:` scope, dropping the **last trusted key** is refused by the API with `409 last_trusted_key`. The page then asks you to confirm: without a trusted key the scope is pinned on first use again, and the next key the registry advertises would be trusted automatically. Confirm only to re-pin on purpose; the page then repeats the call with `force=true`. The check and the drop run under one lock of the scope, so two drops sent at the same moment cannot both remove the last trusted key. In `maven` nothing is pinned on first use, so the last key is dropped without the confirmation. Dropping the last key of `terraform:registry.terraform.io/hashicorp` also leaves releases that are not cached yet refused until a key is trusted again.

## Maven keys from 2.2.20 or a 2.3.0 pre-release

Two older versions stored Maven keys in other shapes. 2.2.20 had no admin API for keys: Maven keys were inserted into the `pgp_keyring` table by hand, a row per key id. A 2.3.0 pre-release stored an uploaded key once per key and once per subkey. Either way a row could hold a whole exported or uploaded block, with several keys or a key with its subkeys, so one key can show as several rows, one with a subkey's id. The upgrade keeps these rows as trusted keys of `maven`. Each row trusts only the key it is keyed by: a primary key's row trusts that key with its subkeys, a subkey's row trusts that subkey alone, and no row trusts another key of the same block. A row whose `key_id_hex` is not 16 upper-case hex digits trusts nothing, as before, and is logged (`pgp_key_read`).

A primary key's row trusts all of that key's subkeys. If you deleted the row of a subkey, by hand on 2.2.20 or on the pre-release, to stop trusting that subkey while its primary key's row stayed, the subkey is trusted again after the upgrade. Check such keys: drop them, then add them again without that subkey.

**Drop** also removes the rows of this old shape (a block of several keys, or a row under a subkey's id) that share a key or subkey with the dropped key: dropping a primary key's row also drops the rows of its subkeys, and dropping a subkey's row also drops its primary key's row. Two rows that each hold one key under its own id, as every row added since the upgrade does, never drop each other, so a drop in a `terraform:` scope removes only the named key. The `PGP_KEY_DROP` audit lists every row removed (`dropped`). **Add key** over an old row that holds several keys keeps the added key alone. To tidy such a key, drop it and add it again with **Add key**.

## Pre-seeding a publisher's key

To make the first fetch of a namespace verify against a key you chose, add the key before first use:

1. Get the publisher's public signing key from the publisher, over a channel you trust, and compare its fingerprint with the one the publisher publishes.
2. On the PGP Keyring page choose **Add key**, set the scope, paste the armored key and save. For HashiCorp's providers the scope is `terraform:registry.terraform.io/hashicorp`.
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
