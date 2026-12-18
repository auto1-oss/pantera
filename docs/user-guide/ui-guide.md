# Management UI

> **Guide:** User Guide | **Section:** Management UI

This page covers the Pantera web-based Management UI, a Vue.js application available at `http://pantera-host:8090/`. The UI provides visual access to repositories, artifacts, search, cooldown monitoring, and administrative functions.

---

## Login

Navigate to `http://pantera-host:8090/login` in your browser.

### Username and Password

1. Enter your Pantera username and password.
2. Click **Sign in**.

### SSO (Okta / Keycloak)

If your organization has configured SSO providers, the login page displays SSO buttons above the manual login form:

1. Click **Continue with okta** (or your configured provider).
2. You are redirected to your identity provider's login page.
3. Complete authentication (including MFA if required).
4. You are redirected back to the Pantera UI with an active session.

SSO providers are configured by your administrator. If no SSO buttons appear, only manual login is available.

### Session

Your session token is stored in the browser's session storage. It persists across page refreshes within the same tab but is cleared when the tab or browser is closed. If your token expires, you are redirected to the login page automatically.

---

## Dashboard

The Dashboard (`/`) is the landing page after login. It provides an at-a-glance overview of your registry:

### Stat Cards

Four summary cards across the top:

| Card | Description |
|------|-------------|
| **Repositories** | Total number of repositories, with the count of distinct package formats |
| **Artifacts** | Total number of indexed artifacts across all repositories |
| **Storage Used** | Aggregate storage consumption (displayed in MB/GB) |
| **Blocked** | Number of artifacts currently held by the cooldown system |

### Top Repositories

Below the stat cards, a ranked table shows the top 5 repositories by artifact count. Each row shows:

- Rank (1-5, with the top 3 highlighted)
- Repository name (clickable link to the detail page)
- Repository type badge
- Usage bar (proportional to artifact count)
- Artifact count
- Storage size

Click **View all** to navigate to the full repository list.

### Grafana Link

If Grafana is configured, a link to the Grafana monitoring dashboard appears in the top-right corner.

---

## Repository Browser

### Repository List (/repositories)

The repository list page shows all repositories you have read access to:

- Filter by repository type using the dropdown.
- Search by repository name using the text field.
- Click a repository name to open its detail page.

### Repository Detail (/repositories/:name)

The detail page varies based on repository type:

**For local and proxy repositories:**

- A breadcrumb-based file browser lets you navigate the directory tree.
- Click folders to drill down, files to view metadata.
- The **Up** button navigates to the parent directory.
- For proxy repositories, a banner notes that only cached artifacts are shown.

**For group repositories:**

- The page displays the list of member repositories.
- Click a member name to navigate to its detail page.
- A banner explains that group repositories are virtual and do not store artifacts directly.

---

## Artifact Details

When you click a file in the repository browser, an **Artifact Detail** dialog opens:

| Field | Description |
|-------|-------------|
| **Path** | Full artifact path within the repository |
| **Size** | File size in human-readable format |
| **Modified** | Last modification timestamp |

### Actions

- **Download** -- Downloads the artifact file to your computer. Uses a short-lived HMAC token for secure, browser-native downloads (no JWT in the URL).
- **Delete** -- Removes the artifact from the repository. Only visible if you have delete permissions.

---

## Search

The Search page (`/search`) provides full-text search across all indexed artifacts:

1. Type your query in the search bar. Results appear automatically after a brief debounce delay (300ms).
2. Results display:
   - Artifact name and full path
   - Repository type badge and repository name
   - Version (if available)
   - File size
3. Use the **Type** filter on the left sidebar to narrow results by package format (Maven, npm, Docker, etc.).
4. The **Repository** section on the left shows which repositories contain matches.
5. Click **Browse** on any result to navigate to that artifact in the repository browser.
6. Use the paginator at the bottom for large result sets.

Search is case-insensitive and tokenizes on dots, dashes, slashes, and underscores. For example, searching `spring-boot` matches `spring.boot`, `spring/boot`, and `spring_boot`.

---

## Cooldown Management Panel

The Cooldown page (`/cooldown`) shows the current state of the cooldown system. Administrators see two tabs, **Blocked artifacts** (described below) and **Inspect package**.

### Cooldown-Enabled Repositories

A list of all repositories with cooldown enabled, showing:

- Repository name and type badge
- Cooldown duration (e.g., `7d`)
- Number of actively blocked artifacts (shown as a red badge)
- **Unblock All** button (visible only with write permissions)

### Blocked Artifacts Table

A paginated, searchable table of all currently blocked artifacts:

| Column | Description |
|--------|-------------|
| Package | Package name |
| Version | Blocked version |
| Repository | Which proxy repository the block applies to |
| Type | Repository type |
| Reason | Block reason: `FRESH_RELEASE` (published upstream less than the minimum age ago) or `NEWER_THAN_CACHE` (newer than the cached version) |
| Remaining | Time until the block expires (displayed as days/hours) |

- Use the search bar to filter by package name, version, or repository.
- Click the unlock button on a row to unblock that specific artifact (requires write permissions).
- Tick one or more rows and use **Unblock selected** in the bar that appears above the table to release them in one request. The result says how many were released and lists any that failed (for example a repository you cannot write to). Changing a filter, the search, the sort, the page or the Active/History switch clears the selection, so nothing you cannot see is acted on.

### Inspect Package (administrators)

The **Inspect package** tab answers "why is this version still hidden (or visible)?" for one package across every proxy and group repository of a type. Pick the repository type (or **Any type**) and start typing any part of the package name: after two characters the field suggests matching packages from the artifacts index and the cooldown records -- every typed word must appear in the name, so `http5`, `jackson databind` or `@types node` all work. Each suggestion shows its type, whether it is **indexed** and/or has **cooldown** records, and the repositories it was found in; choosing one switches to its type and inspects it (Maven and Gradle suggestions are already in the `groupId:artifactId` form the inspector needs). Pressing Enter inspects the text exactly as typed. Optionally narrow to one repository before inspecting. When nothing is known under the exact name, the page shows **No exact match for ... — did you mean:** with clickable alternatives.

The versions table lists every known version with its cooldown state (`blocked`, `released`, `expired` or `none`), when the block ends, and the repositories whose served metadata shows or hides it. A red **mismatch** badge marks a version whose visibility contradicts its cooldown state: released but still hidden, or blocked but still visible. A mismatch means a cache layer still holds stale metadata.

Below the table, one panel per repository shows its mode (and group members), the metadata the repository serves right now (HTTP status and number of visible versions, fetched in-process exactly as a client would get it), the filtered-metadata envelope in L1 (age) and L2 (remaining TTL), and any negative cache entries for the package. Formats whose metadata cannot be inspected yet say so. **Troubleshoot this** opens the Troubleshoot page on that repository's metadata URL.

**Refresh package** clears every cache layer for the package on all nodes (filtered metadata, negative cache, cached upstream metadata), inspects again and shows a before/after summary: which versions became visible in each repository and the mismatch count before and after.

The tab can be deep-linked: `/cooldown?tab=inspect&repoType=npm&package=lodash&repo=npm-proxy` (`repo` is optional).

---

## Set Me Up

Set Me Up generates ready-to-paste client configuration for one repository, with your credentials filled in. It replaces the former Quick Setup page.

**Entry points:**

- **Set Me Up** in the sidebar (`/setup`) shows a searchable grid of formats with the number of repositories you can read for each. Pick a format to open `/setup/<format>`.
- The **Set Me Up** button on a repository's detail page, and the Set Me Up row action on the repository list, open the same panel in a drawer, preselected for that repository.

**Repositories.** The **Repository** picker lists the repositories of that format you can read, grouped into Group, Proxy and Local. A group is the usual choice: it serves your local packages and upstream packages through one URL. When the selected repository is a group or proxy, a **Publish to** picker offers the local repositories of the format, because groups and proxies are read-only and answer `405 Method Not Allowed` to uploads; it defaults to the group's first local member. If no local repository exists, the Publish tab explains that and asks you to contact an administrator.

**Credentials.** The Credentials card shows your username and offers three sources for the token used in the snippets:

- **Generate token** — creates an API token labelled `set-me-up:<format>:<repository>` with an expiry of 1, 7, 30 or 90 days, and fills it into every snippet. The token is masked (with a reveal and a copy button), held in memory only and never written to browser storage; it is gone when the panel closes, so copy it right away. Revoke it on your Profile page.
- **Use my own token** — paste an existing API token. It only fills in the snippets and is not sent anywhere or saved.
- **Placeholders** — snippets show `YOUR_USERNAME` / `YOUR_TOKEN` for you to replace.

If your username contains `@`, snippets that put credentials in a URL use its percent-encoded form.

**Clients and tabs.** Most formats offer several clients (for example npm, pnpm, Yarn 1 and Yarn Berry; pip, uv and Poetry; Docker and Podman; Gradle Kotlin and Groovy DSL). Each client's steps are split into four tabs:

| Tab | Contents |
|-----|----------|
| Configure | One-time client configuration (config files, credentials) |
| Resolve | Install / pull / download from the selected repository |
| Publish | Deploy / push / upload to the publish repository |
| Verify | Commands that confirm the setup works |

Every step has a copy button; configuration files (for example `settings.xml`, `.npmrc`, `pip.conf`, `nuget.config`, `.netrc`) also have a **Download** button, and **Copy all** copies every snippet in the current tab.

**Deep links.** The format page keeps its state in the URL: `/setup/<format>?repo=<repository>&client=<client>&tab=<configure|resolve|publish|verify>`. Share the link to point a colleague at the exact instructions.

**Registry address.** Snippets use the registry URL configured by the administrator (with the global path prefix, if any), or a repository's own configured `url`. If no registry URL is configured, a banner warns that the instructions fall back to the UI's own address, which may not reach the registry; ask an administrator to set **Registry URL** in System Settings (see [Registry URL for Set Me Up](../admin-guide/ui-deployment.md#registry-url-for-set-me-up)).

---

## Profile

The Profile page (`/profile`) shows your user information:

- Username and authentication context
- Email address
- API token management (generate, list, revoke tokens)
- Rejected API keys (v2.2.15+): keys of yours that a tool still sends although they are expired or revoked, with the client address and program, so you can find the tool and replace the key there. The section appears only when there is such a key.

---

## Administration Panels

Admin panels appear in the sidebar under **Administration** only if you have the required permissions. These include:

| Panel | Permission Required | Purpose |
|-------|-------------------|---------|
| Repository Management | `api_repository_permissions:write` | Create, edit, delete repositories |
| Repository Jobs | `api_repository_permissions:delete` | Restore deleted repositories, follow and retry background purge jobs, purge unowned storage directories |
| User Management | `api_user_permissions:write` | Create, edit, enable/disable users |
| Sign-in failures | `api_user_permissions:read` | The users locked now, with their unlock (`api_user_permissions:enable`), and who fails to sign in, with what, and from where: rejected API keys, failed password logins, unconfirmed second factors (v2.2.15+). Each name says whether it is a Pantera user; the lists filter by reason and sort by column, and rejected keys start with the keys issued here (v2.2.19+) |
| Roles & Permissions | `api_role_permissions:write` | Manage RBAC roles |
| Storage Configuration | `api_storage_alias_permissions:create` | Manage storage aliases |
| System Settings | Admin role | Configure server settings, auth providers |
| Negative Cache | Admin role | Find and clear cached "not found" answers |
| Troubleshoot | Admin role | Explain why a URL fails or serves stale metadata |

If you do not see the Administration section, your account has none of these permissions. Contact your administrator for elevated permissions.

The repository form has an **Access** card with **Allow anonymous reads** (`anonymous_read`) and, for local repositories only, **Allow anonymous uploads** (`anonymous_write`; a delete is never granted anonymously). Turning on anonymous reads on a **group** opens a confirmation that lists the group's members: the group's setting decides for everything read through it, whatever the members' own settings are. **Cancel** leaves the box unchecked. See [Anonymous access](../admin-guide/authorization.md#anonymous-access).

A group repository's edit page has a **Routing rules** card (v2.2.15+): the rules that limit a member to the paths it can have, a check of every rule by the server before saving, and **Test a path**, which shows the repositories the group would ask for a path, with the unsaved rules. Rules that come from a nested group are listed read-only. See [Routing rules](../configuration-reference.md#routing-rules).

The cards of the Okta, Keycloak and GitHub providers under **Auth Providers** have a **Password sign-in** control (v2.2.15+): where that provider checks a user name and password. See [Password sign-in](../admin-guide/authentication.md#password-sign-in-where-a-provider-takes-passwords).

### Managing Repositories (/admin/repositories)

The **Manage Repositories** page lists every repository you may read, with the controls an operator needs day to day:

- **Toolbar**: search as you type (the list updates without pressing Enter), a **Format** filter and a **Mode** filter (Hosted, Proxy, Group). The filters, sort and page are kept in the URL, so a reload or the browser's back button returns to the same view.
- **Columns**: Name, Format, Mode, Storage (`fs`, `s3` or the storage alias), Anonymous (`read` / `write` chips when anonymous access is allowed) and Updated (when and by whom). Name, Format and Updated are sortable.
- **Opening a repository**: click its row to open its edit page. Browsing contents and Set Me Up live under **Repositories**.
- **Selection bar**: tick rows and a bar appears with **Anonymous access…** (set anonymous download and upload for all selected repositories at once; allowing downloads on a selection that contains groups asks for a confirmation listing each group and its members, and an upload change skips repositories that are not local) and **Delete…** (type `delete` to confirm). The repositories disappear at once and their data is purged in the background after the server's default restore window (24 hours unless configured otherwise). A repository that is a member of a group is refused and reported by name unless **Also remove them from the groups they are members of** is ticked; after a run the dialog keeps only the repositories that failed, so they can be retried. The result reports how many were deleted and how many failed, and points to **Repository Jobs**.
- **Jobs & deleted** (header, with the `delete` permission) opens [Repository Jobs](#repository-jobs-adminrepository-jobs).

### Creating Repositories

The **Create Repository** page (`/admin/repositories/create`) starts with a **Format** picker: three tabs, **Hosted**, **Proxy** and **Group**, each showing a card per supported format with a one-line description:

- **Maven**, **Gradle**, **Docker**, **npm**, **PyPI**, **Go**, **Helm**, **NuGet**, **Debian**, **RPM**, **Conda**, **RubyGems**, **Conan**, **Hex**, **PHP**, **File**

Each format supports Hosted, Proxy, and/or Group variants where applicable. For example, Go supports Hosted, Proxy, and Group; Gradle supports all three variants. Picking a card reveals the name field and the configuration form. The name is checked as you type, against the same rules the server applies and against existing repositories, so **Create** stays disabled until the name is valid and free. **Edit as JSON** switches the configuration to a raw JSON editor. After creation you return to the list with the new repository highlighted.

### Editing Repositories

The edit page holds the repository's configuration and, for proxy repositories, a **Cooldown** card with the repository-specific window and the cooldown **Exemptions**. The save bar stays at the bottom of the window: one **Save** writes everything that changed and keeps you on the page, **Discard** returns to the last saved state, and leaving with unsaved changes asks for confirmation. **Manage Repositories** at the top returns to the list, with its filters kept when you came from it. **Rename…** and **Delete repository…** live in the **Danger zone** card:

- **Rename…** is instant and moves no data, whatever the repository's size. Clients must use the new name; tick **Keep the old name working for N days** (1-365, 30 when ticked) to keep old client URLs working for that time. No other repository can take the old name meanwhile.
- **Delete repository…** makes the repository disappear at once. Its data is purged in the background after the restore window: the server default (24 hours unless configured otherwise), a custom window of 1-8760 hours, or immediately. Until the purge starts the repository can be restored from **Repository Jobs**, where the UI takes you after the delete. A repository that is a member of a group is refused first; **Remove from groups and delete** deletes it and takes it out of those groups.

### Repository Jobs (/admin/repository-jobs)

Requires the repository `delete` permission and a deployment with a database.

- **Deleted repositories**: name, type, who deleted it and when, and when its purge may start. **Restore** brings it back with its data and group memberships, optionally under another name if its name was taken meanwhile. **Purge now** ends the restore window; it cannot be undone.
- **Jobs**: type, repository, state, phase, objects and rows done, attempts, node, last update and last error. Phases: *waiting* (restore window), *objects* (removing files), *verify* (checking nothing was written meanwhile), *rows* (removing index entries). A **failed** job stays failed until you press **Retry**; it then continues where it stopped. The page refreshes every 5 seconds while a job is pending or running.
- **Unowned storage directories** lists top-level storage directories that hold files but belong to no repository, no deleted repository and no running purge: files left by repository deletes made before 2.2.14 (a removal that failed or was interrupted, or files written while it ran) or by an interrupted rename. Directories whose name starts with `.` or `_` are never listed. The list is empty until you press **Scan storages**; the scan lists every storage that repositories use and can take several seconds on S3, so it never runs on its own. Each row shows the storage location, the directory and the number of objects, counted up to 1,000 (`1,000+` means there are more). Pantera cannot know whether a storage also holds data it does not own, so nothing is removed until you purge a specific directory: **Purge…** asks you to type the directory name, has no restore window, and then appears in **Jobs** as an orphan purge. If a repository owns the directory by then, the purge is refused.

For local repositories of every format except Docker, the form has a **Publishing** card with an **Immutable artifacts** checkbox (the repository's `immutable` setting). It is checked for a new repository: a stored artifact can then never be overwritten, and a re-upload is refused (usually with `409 Conflict`). Uncheck it to let users with `write` permission overwrite. Users with `delete` permission can delete artifacts either way. Editing a repository shows its current value, and saving writes the choice explicitly. Proxy, group and Docker repositories do not show the card (Docker tag moves are controlled by the `overwrite` permission). See [Overwrite rules](getting-started.md#overwrite-rules-immutable).

For a `docker-proxy` repository, the form has a **Tag refresh** card with a **Tag refresh (seconds)** field (the repository's `tag_refresh_seconds` setting): how long a cached image tag (e.g. `latest`) is served before Pantera asks the upstream with a `HEAD` whether the tag moved, from `0` (every pull) to `31536000` (a year). Leave it empty to use the global value, set under **System Settings → Docker Proxy Tags** (default 3600); clearing the field and saving removes the repository's own value. See [Docker proxy tag refresh](../configuration-reference.md#docker-proxy-tag-refresh-auth_settings-table).

### Configuring Group Members

When creating or editing a **Group** repository (e.g., `maven-group`), the **Group Members** section provides:

- **AutoComplete dropdown**: Type to search existing repositories that are compatible with the group type. For a `maven-group`, only `maven` (local) and `maven-proxy` repositories are shown. Each suggestion displays the repository name and type badge.
- **Reordering**: Use the up/down arrow buttons to set resolution priority. The first matching member wins.
- **Create new member**: Click **Create new** to open an inline dialog that creates a new compatible repository and immediately adds it to the member list.

---

## Adding Members to a Group Repository

Group repositories aggregate one or more local and/or proxy repositories into a single virtual URL. When you create or edit a group (for example, `maven-group`, `npm-group`, `go-group`, `docker-group`), the **Group Members** panel on the repository configuration page is where you select which repos belong to the group and in what order.

### The Member Picker (AutoComplete)

Each member row uses a PrimeVue **AutoComplete** control that is pre-filtered to show only repositories compatible with the group type:

- Type any portion of a repository name to filter suggestions live.
- Each suggestion shows the repository name and a small type badge so you can tell locals from proxies at a glance.
- Repos that are already in the member list are hidden from the suggestion set, so you cannot add the same repo twice.
- Selecting a suggestion populates the row with the repo name immediately — no cross-view navigation required.

### Type Compatibility Rule

The picker computes compatible member types from the group type by stripping the `-group` suffix and admitting the base type plus its `-proxy` variant:

| Group type | Compatible member types |
|------------|-------------------------|
| `maven-group` | `maven`, `maven-proxy` |
| `npm-group` | `npm`, `npm-proxy` |
| `docker-group` | `docker`, `docker-proxy` |
| `pypi-group` | `pypi`, `pypi-proxy` |
| `go-group` | `go`, `go-proxy` |
| `gradle-group` | `gradle`, `gradle-proxy` |
| `php-group` | `php`, `php-proxy` |
| `file-group` | `file`, `file-proxy` |

Only repositories whose `type` is one of those values appear in the picker. A `docker-group` will never offer an `npm-proxy` as a candidate, for example.

### Reordering Members

Use the up and down arrow buttons on each row to change resolution priority. When a client requests an artifact, Pantera queries members in the listed order and returns the first match — so heavily used locals or fast proxies belong at the top.

### Create New Member Inline

If the repo you need doesn't exist yet, click **Create new** next to **Add member**. A modal opens with:

- A **Type** dropdown restricted to the same compatibility set described above.
- A **Name** field for the new repository.

Submitting the modal creates the repository through the standard admin API and adds it to the member list in a single step — you never leave the group editor, and the compatible-repos list is refreshed automatically so the new repo is immediately eligible for further edits.

**Note on storage defaults:** the inline create modal currently defaults the new repository to filesystem storage (`storage.type: fs`). Proxy variants also require a remote URL, which the inline modal does not collect — for a proxy member, you will typically create the repository via the full **Create Repository** page (where you can configure `remotes`, authentication, and cooldown) and then add it to the group using the AutoComplete picker.

### Implementation Reference

The group-member picker is implemented in `pantera-ui/src/components/admin/RepoConfigForm.vue` at lines 558-576 (the `AutoComplete` element), with the compatibility rule at `compatibleTypes()` (line 98) and the inline-create handler at `createMemberRepo()` (line 135).

---

## Negative Cache (administrators)

The Negative Cache page (`/admin/neg-cache`) shows the cached "not found" answers that make Pantera return 404 without asking upstream again. With Valkey configured the list is cluster-wide: L2 (Valkey) entries merged with the L1 entries of the node that answered. Without Valkey only that node's L1 is visible. The header shows which node answered and the source (`L2+L1` or `L1-only`).

- **Stats** -- L1 size (this node), L2 size (cluster), hit rate and status.
- **Check a URL** -- paste the URL a client requested, or `/<repo>/<path>`. Every negative cache key the repository (and, for a group, each member) would use for that path is listed with its L1/L2 presence and remaining TTL, under a verdict: *This URL is shadowed by the negative cache* or *not shadowed*. Each present key has a **Clear** button; **Troubleshoot this** opens the Troubleshoot page for the URL.
- **Entries** -- one search box matches package name, version and repository (case-insensitive substring); the Repository and Type dropdowns list the values present in the data. Each row shows scope, type, package, version, tiers (L1/L2) and remaining TTL. **Clear** removes that entry; **Clear package** (after a confirmation) removes every entry for the package in all repositories, tiers and nodes.
- **Advanced** -- invalidation by pattern (exact match per field, `*` wildcard), behind a confirmation dialog and limited to 10 requests per minute.

Every clear reports the number of entries actually removed from L1 and L2, then reloads the list and stats.

---

## Troubleshoot (administrators)

The Troubleshoot page (`/admin/troubleshoot`) explains why a request fails or returns stale metadata. Enter a full client URL or `/<repo>/<path>` and click **Troubleshoot**. The page shows:

- **Verdict** -- one sentence on what the client gets and why, with what to do about it: for example *HTTP 404: none of the repositories asked has this file. Nothing is cached wrongly and nothing failed*, *HTTP 404 from the negative cache of maven-central*, or *HTTP 502. maven-central: its upstream refused the connection*.
- **Repository** -- name, type and mode; for a group, the members in walk order.
- **Parsed request** -- package, version and kind (artifact or metadata), with a link to the cooldown inspector for the package.
- **Response** -- the status, selected headers and the start of the body of an in-process request made as an administrator.
- **Resolution trace** -- what each repository on the way of that request answered, in the order they answered: the members a group asked, then the repository the URL addresses. Each line has the repository, its type, the status, the reason in words with its `event.reason` token (the same token as in the access log), the upstream URL of a proxy, and the time it took. A group that answered from its own negative cache asked no member, and the trace says so.
- **Checks** -- one line per layer (repository, group, negative cache, cooldown, metadata, upstream) with an ok, problem or info status and a message. A problem that has a known remedy offers a button (for example clearing the package from the negative cache or refreshing its metadata); after the fix runs the troubleshoot is repeated automatically.

The request is replayed once. The negative cache is read before the replay: a "not found" the replay itself caches (as any client request for a missing file would) is not reported as a finding and is removed again, so running the check does not change what the next client gets and gives the same answer every time.

A proxy that does not hold the file asks its upstream, as it would for a client, but does not store what the upstream has (v2.2.15+): no file, no metadata document, no entry in the search index, and no background refresh. This holds for every proxy format. A Maven or Gradle proxy answers `200` with a note in place of the file; the others show what the upstream sent. Before 2.2.15 the check cached the file, and a group then asked that proxy first for the artifact. The check still asks the upstream, so a large file is downloaded once, and it still evaluates cooldown as for a client.

The **Package** mode takes a repository type and package name and opens the cooldown inspector. Deep link: `/admin/troubleshoot?url=<url>`.

---

## Keyboard and Navigation Tips

- The sidebar can be collapsed by clicking the toggle for more workspace.
- The sidebar shows your current location with a highlighted active link.
- Use the browser's back/forward buttons to navigate between pages -- the UI uses client-side routing.
- The Profile link is always at the bottom of the sidebar.

---

## Related Pages

- [User Guide Index](index.md)
- [Getting Started](getting-started.md) -- Obtaining access credentials
- [Search and Browse](search-and-browse.md) -- API-based search
- [Cooldown](cooldown.md) -- Understanding cooldown from a user perspective
- [Admin Guide: UI Deployment](../admin-guide/ui-deployment.md) -- Deploying and configuring the UI (for administrators)
