# MyCheckList API

The backend for a shared checklist app. Users sign in with Google through Firebase, create checklists, invite other people to them, and split the items between members.

**Stack:** Kotlin · Spring Boot 4 · PostgreSQL · Flyway · Docker · Kubernetes

**Progress, decisions and next steps:** [docs/PROGRESS.md](docs/PROGRESS.md)

**Status:** Firebase auth, the permission layer, the checklists API and the members API are done: removed members lose access and rejoin with their stars and streaks, members can be listed, the owner can change a member's role, remove a member or transfer ownership, and members can leave a list (their assignments and pending reward requests are cleaned up). The schema includes repeating lists, stars, streaks and rewards; their APIs come after invitations. Owners and editors can send, list and revoke invitations, and invited people accept or decline them from their inbox.

---

## How it works

- **Every list is a template.** Each day (or week, or other period) it's due gets its own **occurrence**: a fresh copy of the items that people tick off. A one-time list has exactly one occurrence.
- **Repeating lists** can be daily, weekly, monthly, every N days/weeks/months, on chosen weekdays (e.g. Mon, Wed, Sat), monthly on a date or on the "last Friday", and can end on a date or after N times.
- A "day" ends at **midnight in the list's time zone**. Then the occurrence closes and items from that day can't be ticked any more. Template edits apply from the next occurrence.
- **Stars (repeating lists only):** you earn them the moment every item assigned to you that day is done. If someone helps by ticking your item, it still counts. Streak tiers raise the reward (1★ up to 4★), and a **team bonus** (+1★ to +3★) is added when everyone finishes. Results are settled at midnight.
- **Storage stays small:** a day's copy is only created when someone opens the list. Item-level detail is kept for 90 days, then compacted to per-person summaries. Repeating lists nobody opens for 14 days pause themselves. Both numbers are in `application.yml`.
- **Rewards:** owners and editors create rewards (title, description, star cost). Members request one, their stars are held, and another owner or editor approves or rejects it.

Full rules, tiers and examples: [docs/PROGRESS.md](docs/PROGRESS.md#stars-and-rewards).

## Data model

```mermaid
erDiagram
    users ||--o{ checklist_members : "is member"
    checklists ||--o{ checklist_members : has
    checklists ||--o| checklist_schedules : "repeats via"
    checklists ||--o{ checklist_invitations : has
    checklist_invitations ||--o{ checklist_invitation_repeats : "repeated by"
    checklists ||--o{ checklist_items : "template items"
    checklist_items ||--o{ item_assignees : "default assignees"
    checklists ||--o{ checklist_occurrences : "one per day/week due"
    checklist_occurrences ||--o{ occurrence_items : "copied items"
    occurrence_items ||--o{ occurrence_item_assignees : "assigned to"
    checklist_occurrences ||--o{ occurrence_member_results : "per person"
    checklists ||--o{ rewards : offers
    rewards ||--o{ reward_redemptions : "requested as"
    checklists ||--o{ star_transactions : ledger
    users ||--o{ admin_audit_log : actor
```

| Table | Purpose |
|---|---|
| `users` | One row per person, created on first sign-in. `platform_role` is `USER` or `SUPER_ADMIN`. |
| `checklists` | A list: `time_zone`, team streak, `archived_at` (soft delete). |
| `checklist_schedules` | The repeat rule. No row = a one-time list. |
| `checklist_members` | `OWNER` (exactly one), `EDITOR`, `VIEWER`, plus cached star balance and streaks. |
| `checklist_invitations` | Invite inbox, matched by email. `PENDING → ACCEPTED / DECLINED / REVOKED / EXPIRED`. |
| `checklist_invitation_repeats` | Who repeated an invite that was already pending, so it shows in their list too. |
| `checklist_items`, `item_assignees` | The template: items in order, and their default assignees. |
| `checklist_occurrences` | One per date the list is due. `OPEN` until midnight, then `CLOSED`. |
| `occurrence_items`, `occurrence_item_assignees` | That day's copy of the items; `completed_at/by` record who ticked each one. |
| `occurrence_member_results` | Per person per occurrence: items assigned and done, stars awarded, streak. |
| `rewards`, `reward_redemptions` | Rewards and requests to redeem them (`PENDING → APPROVED / REJECTED / CANCELLED`). |
| `star_transactions` | The star ledger: every star earned, spent, refunded or adjusted. |
| `admin_audit_log` | Changes a super admin made to other people's data. |

**Permissions**

| | Owner | Editor | Viewer | Super admin |
|---|:-:|:-:|:-:|:-:|
| View list, items, history, rewards | ✓ | ✓ | ✓ | ✓ (any list) |
| Tick items, request rewards | ✓ | ✓ | | ✓ |
| Edit items, schedule, assignees | ✓ | ✓ | | ✓ |
| Invite people | ✓ | ✓ (viewers only) | | ✓ |
| Create, edit and remove rewards; approve redemptions; adjust stars | ✓ | ✓ | | ✓ |
| Change roles, remove members, archive or delete the list | ✓ | | | ✓ |

**Completion:** the first tick completes an item for everyone (`... WHERE completed_at IS NULL`), so when two people tap at the same moment, exactly one wins.

The schema lives in [`src/main/resources/db/migration`](src/main/resources/db/migration). Once a migration has run against a database you keep, **never edit it**; add a new `V2__description.sql` instead. (V1 was rewritten on 2026-10-15, before any real database existed.) To wipe local data: `docker compose down -v`.

---

## One-time setup (macOS)

1. **Docker Desktop:** install it, then go to *Settings → Kubernetes → Enable Kubernetes*. In *Settings → Advanced*, choose **System** for the CLI tools and turn on **Allow the default Docker socket to be used**: without these, `docker` isn't on PATH and Testcontainers can't find Docker.
2. **JDK 21**, for `./gradlew` (tests, `bootRun`) and running the app from IntelliJ: `brew install --cask temurin@21`. Android Studio's bundled JBR is now Java 25, which Gradle 8.14 can't run on.
3. **Firebase:** the project is `mychecklist-e745d`, and it's already the default in config. In the [Firebase console](https://console.firebase.google.com), enable *Authentication → Sign-in method → Google*. To use another project, set `FIREBASE_PROJECT_ID` to its **Project ID** (from *Project settings*), not its project number or display name.

The server doesn't need a Firebase service account. It checks each Firebase ID token against Google's public keys.

## Run locally: option A (fastest for development)

```bash
docker compose up -d db                       # start Postgres
export APP_SUPER_ADMIN_EMAILS=admin@example.com   # optional: see "Super admin" below first
./gradlew bootRun                             # or run MyChecklistApplication in IntelliJ
```

## Run locally: option B (everything in Docker)

```bash
APP_SUPER_ADMIN_EMAILS=admin@example.com docker compose up --build   # optional: see "Super admin" below first
```

## Run locally: option C (Kubernetes, Docker Desktop)

```bash
# 1. Edit k8s/api.yaml → set APP_SUPER_ADMIN_EMAILS
docker build -t mychecklist-api:dev .
kubectl apply -k k8s/
kubectl -n mychecklist get pods -w            # wait for api to be Running 1/1
curl http://localhost:30080/actuator/health
```

After you change the code: `docker build -t mychecklist-api:dev . && kubectl -n mychecklist rollout restart deployment/api`
To tear it all down: `kubectl delete -k k8s/`

## Run the tests

```bash
./gradlew test     # needs Docker running; Testcontainers starts a temporary Postgres
```

The report is at `build/reports/tests/test/index.html`. GitHub Actions also runs the tests on every pull request and every push to `main` (`.github/workflows/tests.yml`); when they fail, the report is attached to the run as `test-report`. API tests use fake tokens (`jwt()`), so no real Firebase account is needed.

## Working on a ticket

Never commit straight to `main`. Make one branch per ticket pair (e.g. `12-13-transfer-ownership`), write the tests first, then the code (both on that branch), then open one PR and run `/review-pr` in Claude Code. It lists the risks in the PR, you choose fix / backlog / drop / discuss for each, and every risk ends as a resolved PR thread. Full steps: [docs/PROGRESS.md](docs/PROGRESS.md#how-we-work-on-a-ticket).

## Try the API

Get an ID token in your app with `Firebase.auth.currentUser?.getIdToken(false)`, then:

```bash
TOKEN=eyJhbGci...
curl -H "Authorization: Bearer $TOKEN" http://localhost:8080/api/me
curl -H "Authorization: Bearer $TOKEN" http://localhost:8080/api/admin/users   # super admin only
```

### Test with a real token, no app needed

Use test users with an email and password, from Postman or `curl`.

1. In the [Firebase console](https://console.firebase.google.com), turn on *Authentication → Sign-in method → Email/Password*, and add users under *Authentication → Users*. With Gmail, `you+owner@gmail.com` and `you+guest@gmail.com` are two users that share your inbox. Copy the **Web API key** from *Project settings*. Don't commit the key or the passwords.
2. **Sign in:** `POST https://identitytoolkit.googleapis.com/v1/accounts:signInWithPassword?key=<key>` with `{"email": "...", "password": "...", "returnSecureToken": true}`. The `idToken` in the answer is your bearer token, for an hour.
3. **Verify the email**, once per user: `POST https://identitytoolkit.googleapis.com/v1/accounts:sendOobCode?key=<key>` with `{"requestType": "VERIFY_EMAIL", "idToken": "..."}`. Click the link in the email, then sign in again: the old token still says unverified, and gets a 403.
4. When you're done, `docker compose down -v` deletes the local database, so V1 can still be edited (see [Data model](#data-model)).

### Endpoints

| Endpoint | Auth | Notes |
|---|---|---|
| `GET /actuator/health` | public | Kubernetes probes use `/liveness` and `/readiness` |
| `GET /api/me` | any user | Creates your user row on first call |
| `GET /api/me/invitations` | any user | Your invite inbox, newest first: `checklistTitle`, `invitedByName` (null if a super admin sent it), `role`, `createdAt`, `expiresAt`. Always empty for super admins |
| `POST /api/me/invitations/{invitationId}/accept` | the invited person | Joins the list and returns it. Safe to repeat while you're a member. 404 if the invite isn't yours or isn't pending, 409 on an archived list |
| `POST /api/me/invitations/{invitationId}/decline` | the invited person | 204, archived lists too. Safe to repeat |
| `GET /api/admin/users` | super admin | |
| `POST /api/checklists` | any user except super admins (403) | Creates a list; you become OWNER. Body: `title`, `description?`, `timeZone?` (IANA, e.g. `America/Vancouver`; default `UTC`) |
| `GET /api/checklists[?archived=true]` | any user | Lists you're a member of |
| `GET /api/checklists/{id}` | viewer+ | |
| `PATCH /api/checklists/{id}` | editor+ | `title`, `description`, `timeZone` |
| `POST /api/checklists/{id}/archive` · `/unarchive` | owner | Archived lists are read-only |
| `DELETE /api/checklists/{id}?confirm=true` | owner | Permanent |
| `GET /api/checklists/{id}/members` | viewer+ | Active members, the owner first. Emails only for the owner and super admins |
| `PATCH /api/checklists/{id}/members/{userId}` | owner | `role`: `EDITOR` or `VIEWER`. Returns the updated member. The owner's role can't be changed (409) |
| `DELETE /api/checklists/{id}/members/{userId}` | owner | Removes an editor or viewer (204). They're unassigned from unfinished items and their pending reward requests are refunded, and pending invites to them for this list are revoked; they keep their stars if they rejoin. The owner can't be removed (409) |
| `POST /api/checklists/{id}/leave` | editor, viewer | Leaves the list (204), archived lists too. The owner must transfer ownership first (409) |
| `POST /api/checklists/{id}/transfer-ownership` | owner | `userId` of an editor or viewer, who becomes the owner at once; the old owner becomes an editor. Returns the members list. 409 if they already own 200 lists |
| `POST /api/checklists/{id}/invitations` | editor+ | `email`, `role`: `EDITOR` (only the owner can) or `VIEWER`. Always 204 with no body. If they already have a pending invite, the owner can change its role this way; an editor's repeat changes nothing. 409 at 50 pending invites, or (owner only) if they're already a member |
| `GET /api/checklists/{id}/invitations` | editor+ | Newest first. The owner sees every pending invite. Editors see only the ones they sent or repeated, and for 30 days the ones someone else revoked (`status`, `revokedByName`, `revokedByRole`). Super admins are never named |
| `DELETE /api/checklists/{id}/invitations/{invitationId}` | editor+ | Revokes a pending invite (204). Editors can revoke only the ones they sent (403) |

Every request needs an account whose email Firebase has **verified**; otherwise it gets 403 "Verify your email before logging in".

Errors come back as [RFC 7807](https://www.rfc-editor.org/rfc/rfc7807) JSON (`status`, `title`, `detail`). If you aren't a member of a list, you get **404**, the same as for a list that doesn't exist. If your role is too low, you get **403**.

## Code layout

```
src/main/kotlin/com/mychecklist/
├── MyChecklistApplication.kt
├── config/          SecurityConfig (Firebase JWT), AppProperties, WebConfig, ClockConfig
├── common/          EmailMasking (maskEmail, for logs)
│   └── error/       ApiExceptions, ApiExceptionHandler (RFC 7807 errors)
├── user/            UserService (token → user row), @CurrentUser
│   ├── api/         MeController, UserResponse
│   ├── domain/      User, PlatformRole
│   └── data/        UserRepository
├── checklist/       ChecklistService, ChecklistAccessService (permissions)
│   ├── api/         ChecklistController, ChecklistDtos
│   ├── domain/      Checklist, ChecklistMember, MemberRole
│   └── data/        ChecklistRepository, ChecklistMemberRepository
├── member/          MemberService (list, add or restore, change role, remove, leave); uses checklist/'s member entity
│   └── api/         MemberController, MemberDtos
├── invitation/      InvitationService (send, list, revoke; inbox, accept, decline)
│   ├── api/         InvitationController, InboxController, InvitationDtos
│   ├── domain/      ChecklistInvitation, InvitationStatus
│   └── data/        ChecklistInvitationRepository
├── item/            domain/ ChecklistItem, ItemAssignee (the template) · data/
├── schedule/        domain/ ChecklistSchedule, RepeatFrequency · data/
├── occurrence/      domain/ ChecklistOccurrence, OccurrenceItem, OccurrenceItemAssignee, OccurrenceMemberResult · data/
├── stars/           domain/ StarTransaction, StarTransactionType · data/
├── reward/          domain/ Reward, RewardRedemption, RedemptionStatus · data/
└── admin/           AdminAuditService · api/ AdminController · domain/ AdminAuditLog · data/
```

Every feature uses the same layout:

| Folder | Holds |
| --- | --- |
| `api/` | Controllers, plus the `…Request` and `…Response` classes (DTOs) |
| `domain/` | Entities (one per file) and their enums |
| `data/` | Repositories (database queries) |
| `XService.kt` at the feature root | Business rules and transactions |

**Rules:**

- Controllers only call services.
- Entities are never returned to the app; use a `…Response` class.
- A feature uses another feature's *service*, not its repositories. The exception is `ChecklistAccessService`, which every feature uses for permission checks.
- Tests follow the same folders. Shared test helpers go in `src/test/.../support/`.

**Rule for new endpoints:** take `@CurrentUser user: User`. Anything that touches a checklist must call `ChecklistAccessService.requireAccess(checklistId, user, minimumRole)` first, then `auditIfAdmin(...)` after a write. It also locks the list against an archive or delete at the same moment; see `ListLock` for when to choose the lock yourself, and add new writes to `ArchiveOrDeleteOverlapTest`. Never build SQL by joining strings.

## Super admin

Super admin status is controlled by the `APP_SUPER_ADMIN_EMAILS` setting, a comma-separated list. On every sign-in, a user whose **verified** email is on that list becomes `SUPER_ADMIN`, and everyone else becomes `USER`. Nobody can grant the role through the API.

> **⚠️ NOTE: ONLY use emails that will NEVER use the checklist app.**
> Super admins are separate overseer accounts (for a web dashboard planned for later). They can't create, own or join lists. Never put your own everyday email in this setting. If an email in the setting still belongs to someone on a list, they stay `USER` until they've left every list, and a warning is logged.

To edit the database directly, connect any Postgres client (TablePlus, DBeaver, IntelliJ's Database tool) to `localhost:5432`, database, user and password all set to `mychecklist`. On Kubernetes, first run `kubectl -n mychecklist port-forward svc/postgres 5432:5432`.

## Going online later (free-tier ideas)

- **Database:** create a [Neon](https://neon.tech) project and set `DB_URL=jdbc:postgresql://<host>/<db>?sslmode=require`, plus `DB_USERNAME` and `DB_PASSWORD`. Flyway creates the tables on first start.
- **App:** this repo builds a standard Docker image, so it can run on any container host. Cloudflare doesn't offer Kubernetes. For Kubernetes online, a common free option is k3s on Oracle Cloud's free tier.
