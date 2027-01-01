# MyCheckList Backend — Progress Log

> **This file is the main record of project progress.** Update it at the end of every work session: the status, the roadmap checkboxes and the session log.

Last updated: 2026-12-31

## Status

The database now supports **repeating lists, stars, streaks and rewards**. The schema is done, and the entities match it. The APIs for these features haven't been built yet.

The **Members API is done**: removed members now lose access (soft removal), `MemberService.addOrRestore` is the one way to add someone to a list, and `GET /api/checklists/{id}/members` lists a list's members (#6/#7, PR #22). A rejoin restores the old row with a new join date. The owner can switch members between editor and viewer with `PATCH /api/checklists/{id}/members/{userId}` (#4/#5, PR #23). The owner can remove an editor or viewer with `DELETE /api/checklists/{id}/members/{userId}`, and editors and viewers can leave with `POST /api/checklists/{id}/leave`, archived lists included (#8/#9, PR #31). Both keep the member row (`removed_at`) with its stars, and clean up in the same transaction: the person is unassigned from template items and from unfinished items on open days, and their pending reward requests are cancelled and refunded (#10/#11, PR #33). The owner (or a super admin) hands the list to an active editor or viewer with `POST /api/checklists/{id}/transfer-ownership`; the old owner becomes an editor (#12/#13 and #24, PR #35). Super admins can't create or join lists (403); an email in `APP_SUPER_ADMIN_EMAILS` whose owner is still on a list stays `USER` until they've left every list (#20/#21, PR #28).

**Invitations** can be sent, listed and revoked (#38/#39, PR #44), and an editor sees who revoked an invite they sent or repeated (#45/#46, PR #47). Invited people see their invites in an inbox and accept or decline them (#40/#41, PR #49, which also made joining twice at once safe, #17). Clearing emails from old invites (#42/#43) is left.

**A verified email is needed for the whole app** (#41): anything else gets a 403.

`./gradlew test` passes **321 of 321** (2026-12-31, and on CI; merged to `main` in PR #49).

- **Repo:** [github.com/munl/MyCheckList](https://github.com/munl/MyCheckList), branch `main`
- **Firebase project ID:** `mychecklist-e745d` (the default in config)
- **Done:** database schema (including schedules, occurrences, stars and rewards), Firebase sign-in, user records, the super admin role, Docker and Kubernetes setup, the authorization layer, the checklists API, shared test helpers (#1), removed members lose access and rejoin with their stars (#2/#3), list members (#6/#7), change a member's role (#4/#5), super admins can't be on lists (#20/#21), remove a member and leave (#8/#9), clean-up on removal (#10/#11), transfer ownership (#12/#13, #24), send, list and revoke invitations (#38/#39), show who revoked an invitation (#45/#46), changes at the same moment as an archive or delete (#36), invite inbox, accept and decline, and verified emails only (#40/#41, #17)
- **Next:** the [Invitations API](#invitations-api) (#38–#43; only #42/#43 is left), then the Items and Occurrences API (which includes earning stars)

### Pick up here

1. Build the **[Invitations API](#invitations-api)**. #38/#39 (PR #44), #45/#46 (PR #47), [#36](https://github.com/munl/MyCheckList/issues/36) (PR #48) and #40/#41 (PR #49) are done. **Start with #42/#43** (clear emails from old invites) on a branch `42-43-clear-old-emails`. Two questions to settle with Jian first: are accepted invites cleared too (suggested: yes, 30 days after they're accepted), and is there still no database we keep (then V1 can be edited; otherwise a new migration). Inbox only; no email sending in V1.
2. Build the **Schedule, Items and Occurrences API**. See [Repeating lists](#repeating-lists) and [Stars and rewards](#stars-and-rewards) below for the rules. Assigning must follow the "Assigning" rule in Decisions.
3. Every endpoint goes through `ChecklistAccessService.requireAccess`, with tests for outsiders (404) and roles that are too low (403).
4. In parallel: finish Firebase Google sign-in and call `GET /api/me` with a real token from the Android app. Before that, the invite flow can be tried with two test users and Postman; see [Test with a real token](../README.md#test-with-a-real-token-no-app-needed) in the README. Not done yet: all tests so far use fake tokens.
5. Open backlog from reviews: [#26](https://github.com/munl/MyCheckList/issues/26) (field errors for unreadable values).

### How we work on a ticket

1. **Never commit straight to `main`.** Make one branch per ticket pair, with the issue numbers first: e.g. `12-13-transfer-ownership` for the tests ticket #12 and the build ticket #13.
2. Write the tests first, then the code, until `./gradlew test` passes in full. Both commits go on the same branch, and the PR comes **after** the code, not after the tests.
3. Open a PR (put `Closes #12, closes #13` in the description: GitHub needs the keyword before **each** number, or only the first issue closes). GitHub Actions runs the whole test suite on it (`.github/workflows/tests.yml`, the **Tests** check); it must pass before the PR can be merged.
4. Run **`/review-pr`** (the skill is in `.claude/skills/review-pr/SKILL.md`). A separate reviewer agent lists the risks: anything that could break behaviour, open a security hole or lose data. No style nitpicks. It skips risks that another open ticket already plans, decisions recorded below, and things already raised on the PR.
5. Reply with a choice for each risk, e.g. `fix 1,3 · backlog 2 · drop 4 (fine for MVP) · discuss 5`. Then:
   - each risk gets its own thread on the PR (Jian previews the text first)
   - fixes are done test-first, one commit each, and pushed after Jian's OK
   - backlog items become single GitHub issues labelled `backlog`, on the project board
   - drops can be recorded in Decisions
6. Each thread gets a reply with the outcome (commit, issue link or reason) and is then resolved. **No open threads = review done.** Re-run `/review-pr` for a full re-review.

### About the database and migrations

No real database has been created yet. `./gradlew test` uses a temporary Postgres that Testcontainers deletes after each run. That's why the new tables were written straight into `V1__initial_schema.sql` instead of a `V2` migration.

**From the first time the app runs against a database we keep** (local `docker compose`, Kubernetes or Neon), V1 is frozen and every change goes in `V2__…`, `V3__…`. To wipe a local database and start fresh: `docker compose down -v` (the `-v` deletes the data volume), or `kubectl delete -k k8s/` for Kubernetes.

## Decisions made

| Topic | Decision | Why |
| --- | --- | --- |
| Stack | Kotlin 2.2, Spring Boot 4.0.8, Java 21, Gradle 8.14 | Spring Boot 3.5 is past end of life; Kotlin matches Jian's Android background |
| Architecture | A modular monolith: one Spring Boot app and one database. Code is organized **by feature** (`user/`, `checklist/`, `occurrence/`, `stars/`, `reward/`...), each with `api/`, `domain/` and `data/` subfolders, following the Spring Boot docs' recommended layout | The data is tightly linked, so splitting it into services gains nothing at this scale. To scale, add replicas. A notifications worker is the first candidate to split out later |
| Database | PostgreSQL, with the schema managed by Flyway migrations | Versioned SQL files; the app refuses to start if the code and tables disagree |
| Auth | Firebase Google sign-in; the server checks the ID token against Google's public keys | No service account file needed |
| Permissions | All checklist access goes through `ChecklistAccessService.requireAccess(...)`. Non-member: 404. Role too low: 403. Archived list: 409 on writes | One place to get right; IDs can't be probed |
| Errors | RFC 7807 `ProblemDetail` JSON. No stack traces, SQL or exception messages | Consistent for clients; doesn't leak internals |
| Field errors for unreadable values | A field the server can't read (e.g. `{"role": "ADMIN"}`, `"editor"`, `1`) should get the usual 400 field error: `"detail": "Request has invalid fields"` with `errors: [{"field": "role", "message": "role has an invalid value"}]`. Always `"<field> has an invalid value"`: **never repeat the value sent**, never Jackson's own message (it has class names), no "allowed values" list (it would offer OWNER). Broken JSON keeps `"Failed to read request"`. Planned in backlog [#26](https://github.com/munl/MyCheckList/issues/26) (decided 2026-11-07) | Today these get only "Failed to read request", so the app developer can't tell which field was wrong. Not echoing the value means nothing unnecessary goes back |
| Hosting now | Local only: Docker Compose, or Kubernetes through Docker Desktop | Free, good for learning |
| Hosting later | Neon for Postgres; the app on a container host (Cloudflare Containers), or k3s on Oracle's free tier for Kubernetes online | Cloudflare doesn't run Kubernetes |
| List roles | Owner (one per list), Editor, Viewer | |
| Super admin | `users.platform_role = SUPER_ADMIN`, set from the `APP_SUPER_ADMIN_EMAILS` setting; requires a verified email; changes go to `admin_audit_log` | The role can't be granted through the API |
| Super admins are never on lists | Super admins are **separate accounts** with their own emails, made for overseers who will use a **web dashboard (planned for later)** to see and change anything, audited. They are never members of a list: creating a list → 403, `MemberService.addOrRestore` → 403, and an invite to their email is **saved and shown as pending like any other**, but never appears in their inbox and can't be accepted (changed 2026-12-29; before: nothing saved). If an email is added to `APP_SUPER_ADMIN_EMAILS` while that person is still on a list, they stay `USER` at sign-in (a warning is logged with the email masked, **at most once a day per person**) until they've left every list. While they wait they're a normal user and can still create and join lists: only someone whose role is already `SUPER_ADMIN` is blocked. **Only put emails in the setting that will never use the app** (the note is in the config files and README). Tickets #20/#21 (decided 2026-10-30; the waiting case and the warning on 2026-11-08) | They're auditors, not list users, so a role on a list would mix the two. Saving the invite keeps the email privacy rule: if it were missing from the pending list, the inviter could tell the address was special |
| Super admin promotion race | If someone in `APP_SUPER_ADMIN_EMAILS` is promoted at the exact moment they're added to a list, they can briefly be a super admin on a list. Accepted, no lock (PR #28 review, 2026-11-08) | Very unlikely, it corrects itself on their next request, and admin emails are separate accounts added by hand |
| Invites | By email, into an in-app inbox to accept or decline. **V1 ships with the inbox only.** Invite emails are a nice-to-have for later and will use **Resend** (free tier: 3,000 a month, 100 a day; Brevo, at 300 a day, is the fallback). The invite code is built so email can be added without changing the API: the invite and a "send email" job are saved in one transaction, and a background job sends the email and retries. A failed or skipped email never breaks the invite | So invites don't depend on email; sending needs our own domain (~$10–15 a year) for SPF/DKIM |
| Repeat invites and reminders | If someone already has a **pending** invite to a list, there's never a second invite. **The owner (or a super admin) inviting with a different role changes the pending invite:** new role, another 30 days, and they become its sender, so an editor who sent it still sees it but can't revoke it. **An editor's repeat never changes the invite** (the owner overrules editors), but it then also shows in that editor's pending list, with its real sender and role, so theirs doesn't look like it failed. With the same role nothing changes. When invite emails arrive, a real role change sends "Your invitation has been updated to editor" (changed 2026-12-29, PR #44 review; before: a different role was ignored). An **expired** invite doesn't block a new one. The owner can send a **reminder** to a pending invitee, which sends a new email (comes with invite emails, after V1). Joining a list you're already an active member of changes nothing (`MemberService.addOrRestore` leaves the row as it is) | Avoids duplicate invites and spam; reminders are a deliberate owner action (decided 2026-10-23) |
| Inviting someone already on the list | The **owner** (or a super admin) gets 409 "They're already a member". For an **editor** it's saved and shown as pending like any other invite, but hidden from the member's inbox. When someone leaves or is removed, any pending invite to them for that list is **revoked** in the same transaction (decided 2026-12-29, #38) | Owners can already see members' emails, so the 409 reveals nothing. Editors can't, and could otherwise test which addresses belong to people on the list. Without the revoke, a hidden invite would let a removed member back in |
| Verified email for invites | Seeing, accepting or declining invites needs an email that Firebase has **verified** (decided 2026-12-29, #40) | Invites are matched by email, so someone could otherwise sign up with another person's address and take their invite |
| Verified email to use the app | Nobody can use the app until their email is **verified**: the server refuses every `/api` request with a 403 "Verify your email before logging in" and saves no user row. Covers the invites rule above too. Built in #41 (`UserService.syncFromToken`). Google emails normally arrive verified, so Google users don't notice it (decided 2026-12-31) | An unverified account could otherwise use someone else's address, take their invites, and block the real owner from signing in (emails are unique) |
| Inbox answers | Accepting returns 200 with the checklist, and a second accept of the same invite gets the same 200 while they're still a member. Declining returns 204, and declining again too. The inbox shows the list title, the inviter's name (never a super admin's), the role, the sent date and the expiry date (decided 2026-12-31, #40) | A double tap is harmless, and the app can open the list at once |
| Invites don't change a member's role | Once someone is on a list, invites to it never show in their inbox. Only the owner changes a member's role, directly and at once, with no accept step; the member gets a notification later (see Roadmap). When the owner gets the 409 "They're already a member", the app can offer to change the role instead (decided 2026-12-31) | A member could ignore a demotion, editors could send demotions, and an answered invite would tell an editor whose email is on the list |
| Answering an invite | Declining is final until they're invited again. An accepted invite doesn't let someone back in after they leave or are removed. Super admins get 403. An invite to a list they're already on is 404 and stays pending. Invites to archived lists are shown, but accepting is a 409 (decided 2026-12-31, #41) | One clear answer per invite, and nothing that tells an editor who is already a member |
| Invites sent by a removed editor | They stay valid when the editor is removed or leaves. The owner sees every pending invite and can revoke any of them (PR #49 review, 2026-12-31) | The invite was allowed when it was sent, and editors can only invite viewers. Accepted: an editor could invite their own second email before being removed |
| Invite rules | The owner sees and revokes every pending invite; editors see the ones they sent or repeated, and revoke only the ones they sent. Invites expire after **30 days** and are hidden from then on. At most **50** pending invites per list. Archived lists: no sending, revoking or accepting (409); listing and declining work (decided 2026-12-29) | Limits spam, and editors don't see addresses that others invited |
| Revoked invites | An editor keeps seeing an invite they sent or repeated for **30 days** after someone else revokes it. Revoked by the owner: with the owner's name ("Revoked by Olive (owner)"). Revoked by a super admin, or because the invited person left or was removed: just "Revoked". Revoked by the editor themselves: it disappears. A new invite to the same person that the editor can see replaces it. Who can revoke doesn't change: the owner any invite, an editor the ones they sent. Tickets #45/#46 (decided 2026-12-29) | So an editor knows why their invite is gone. Naming someone when a member left would be untrue |
| Super admins aren't named on invites | When a super admin sends an invite or changes its role, the list leaves out the sender's name and ID. The audit log still has them. It goes by their role **when they sent it** (`invited_by_role`, empty for a super admin), not their role today, so becoming or no longer being a super admin changes nothing (PR #47 review). The invite inbox follows this too. Tickets #45/#46 (decided 2026-12-29) | Nobody should learn who the admins are |
| Hint when a member leaves | If an editor invited someone who was already a member, that invite disappears from the editor's pending list when the member leaves, which hints at whose email it was. Accepted (PR #44 review, 2026-12-29) | The editor must guess the right address first and then wait for that person to leave. Hiding it would mean showing invites that no longer work |
| Pending-invites limit race | Invites sent at the same moment can take a list slightly over the 50 limit. Accepted, no lock (2026-12-29) | Like the owned-lists limit, it guards against abuse, not exact counts |
| Email privacy | Show emails only where needed (members list: names, and emails to owners at most). Never log email addresses (mask them, e.g. `j***@gmail.com`). Invite responses never reveal whether an account exists. Clear the email from declined, revoked and expired invites after ~30 days. When email sending arrives: one recipient per message, no free-form inviter text, rate limits on invites, an opt-out, and the API key kept in env vars or a Kubernetes Secret. No column-level encryption in V1 | Covers the realistic ways addresses leak. Encryption would need a blind-index lookup column and key management, and Firebase already holds the same addresses |
| SQL injection | Every query uses bound parameters: Spring Data derived queries, or `@Query` with `:named` params. **Never build SQL or JPQL by joining or interpolating strings**, including for sorting and filtering (use an allowlist of column names). All input is validated with Bean Validation (`@Email`, `@Size`...) before it reaches a service | Checked 2026-10-21: all 8 custom queries are parameterized |
| Code review | Every change goes on a branch and a PR. `/review-pr` finds risks; Jian decides fix / backlog / drop / discuss for each. One resolved PR thread per risk, with a "Review drafted with Claude Code" footer. Only open tickets count as "already planned" | Catches real breakage without nitpicks, keeps a record on the PR, and stops review findings from getting lost or duplicating planned tickets |
| Assignment | Zero, one or many assignees per item; a list can be filtered by person | Works for both single-owner and shared tasks |
| Completion | "First one wins": the first tick completes the item for everyone. **Helping counts**, so if someone else ticks your item, it counts for you | Encourages helping each other |
| Repeating lists | Every list is a **template**; each day or week it's due gets its own **occurrence** (a fresh copy). A one-time list has exactly one occurrence | One model for both kinds of list, with full history |
| Repeat options | Daily, weekly, monthly, every N days/weeks/months, chosen weekdays (e.g. Mon, Wed, Sat), monthly on a date or on the "Nth/last weekday"; can end on a date or after N times | Covers the custom options asked for |
| Day boundary | Midnight in the **list's own time zone** (set by the owner, defaulting to their phone's zone) | Everyone on a list shares one "today" |
| Template edits | Apply from the **next** occurrence; today's copy doesn't change | Stops anyone removing undone items to fake completion |
| Past days | **Closed at midnight.** Items from previous days can't be ticked | Streaks can't be patched later |
| Stars | Only on **repeating** lists. You earn them when **all items assigned to you** in an occurrence are done | Fair when work is split |
| No items that day | The day is **skipped**: no star, and the streak isn't broken | |
| Star timing | Awarded **instantly** when your last item is ticked. Taken back if an item is unticked before midnight. **Settled at midnight** | Instant reward feeling, and the final result is correct |
| Compounding | Streak tiers with a cap, for you and for the team (table below). Tiers live in config so they can be tuned. **Global only; owners can't change them per list** (decided 2026-10-21) | Owners already control what each reward costs, which does the same job. Per-list tiers can come later in a migration without breaking anything |
| Reward cost suggestions | The client app suggests star costs by reward size (e.g. small, medium, large) when creating a reward. The owner can always enter any cost from 1 to 100,000. The server may expose the tiers (e.g. `GET /api/config/stars`) so the app's suggestions follow the tiers if they're tuned | Helps owners pick fair costs without needing per-list tiers |
| Team bonus | When **everyone** with items finishes, each of them gets a bonus that grows with the team streak and has a cap | Rewards working together |
| Non-daily lists | One star "unit" per occurrence (a weekly list counts streaks in weeks) | |
| Rewards | Per list. Owners **and editors** create, edit and remove them, and can change the star cost at any time. Redemptions are unlimited | |
| Redeeming | A member requests it, stars are **held** straight away, and an owner or editor approves (stars spent) or rejects (stars refunded). **You can't approve your own request** unless you're the only owner or editor | Prevents spending the same stars twice, and self-approval |
| Adjustments | Owners and editors can add or remove stars by hand, **with a reason**; every change is in the star ledger | Balances can always be explained |
| Storage growth | Grows **linearly**: about 0.5 KB per item per day it's due, so a 10-item daily list is about 2 MB a year. Kept in check three ways (below) | Neon's free plan has 1 GB per project; that lasts years at family scale, about 1 year at 1,000 active users |
| Lazy occurrences | A day's copy is created **only when someone opens or ticks the list**. A due day with no copy counts as missed, worked out from the schedule | Abandoned lists cost no storage |
| History compaction | After **90 days** (`app.history.full-detail-days`), a nightly job deletes that day's item copies but keeps the per-person results, the list totals (`item_count`, `completed_item_count`) and the star ledger | Cuts history storage by ~90%. The 90 days can be raised later |
| Auto-pause | Repeating lists that nobody has opened for **14 days** (`app.schedule.auto-pause-after-days`) are paused: no new days, and missed days don't break streaks. Opening the list resumes it | No growth from lists people stopped using |
| Push notifications | **Firebase Cloud Messaging** (free, no message limits). The server sends through the Firebase Admin SDK, which needs a service account key kept in an env var or Kubernetes Secret, never in git. New tables: `device_tokens` (registered after sign-in, deleted on sign-out or when FCM rejects them, stored with the phone's time zone) and per-person notification preferences. Notification text has no email addresses or item details (lock screens are visible). Every type can be turned off | FCM is already part of the Firebase project |
| Streak-at-risk reminder (V1) | Sent **3 hours before the list's deadline** (midnight in the **list's** time zone, so 9 pm list time; `app.notifications.streak-reminder-hours-before=3`). Goes only to members with unfinished items assigned to them in today's occurrence, on repeating lists that aren't paused. **Quiet hours:** skipped if it would land between 10 pm and 8 am in the *person's own* time zone (from their device). At most one per person per list per day | Timing from the list's deadline is correct for every member wherever they are; quiet hours stop a member in a different zone from being woken up |
| Building features | **Test-first (TDD).** Agree the rules by questions, write the tests from them as their own ticket (merged with `@Disabled("Waiting on #N")` so `main` stays green), then a Build ticket switches them on and writes the code. A test is only changed after checking the rule with Jian. Small tickets and small PRs, one piece at a time | So tests check the agreed rules, not whatever the code happens to do |
| Removing members | **Soft removal:** leaving or being removed sets `checklist_members.removed_at`; the row is kept. They lose access at once (404, like an outsider). In the same transaction they're unassigned from the template and from **unfinished** items on every **open** day (finished items keep them, to show who did the work; closed days untouched), pending invites to them for that list are revoked (#39), and pending reward requests are cancelled and refunded (`decided_by` and the refund's `created_by` are whoever caused it; reason "Member removed" or "Left the list"; decided 2026-11-09, built in #11). Stars they already earned today are kept, and aren't taken back at midnight. A rejoin restores the same row with their old stars and streaks, and a **new join date** | Keeps star history and past days complete, and the cached balance consistent with the ledger |
| Assigning | **Only active members can be assigned** to an item. Any code that assigns people, or copies a template's assignees into a new day's copy, must check `removed_at IS NULL` (for example with `findByIdAndRemovedAtIsNull`) Check and lock in one step: `SELECT … FOR SHARE` on their member row with `removed_at IS NULL`, so a removal in progress finishes first and the assign then gets 404. Saving a reward request doesn't use `FOR SHARE`: it takes the stars with one targeted update that also checks `removed_at IS NULL` (see "Lock order") (PR #33 review) | The database link to `checklist_members` can't do it: removed members keep their row (found in review, PR #16) |
| Removed members and stars | Anything that counts people for stars ignores members with `removed_at` set. **At midnight** they get no stars, their streak doesn't change (a rejoin brings back the streak they left with), and they don't count toward "everyone finished" for the team bonus. **Ticking** an item gives stars only to its active assignees. The **streak-at-risk reminder** only goes to active members (decided 2026-11-09, PR #33 review) | Their member result row and finished items are kept as history, so without this a removed member would break the team bonus, lose their streak, or earn stars after leaving |
| Reward request status | Every status change of a reward request (approve, reject, cancel, and the removal clean-up) is a **targeted `UPDATE … WHERE status = 'PENDING'`**. If it changes no row, the answer is 409 "This request was already decided". Never load the request and save the whole row. Reject and cancel lock the requester's member row first (see "Lock order") (decided 2026-11-09, PR #33 review) | An approve that saved the whole row could overwrite a removal's cancel and refund: a free reward, and a ledger that no longer matches |
| Archive or delete at the same moment | Every write locks the `checklists` row before checking anything, so an archive or delete either finishes first (the write gets 409 or 404) or waits for the write. Writes inside a list share the lock (`ListLock.KEEP`, `FOR SHARE`) and don't wait for each other; editing, archiving, unarchiving and deleting the list take it alone (`ListLock.CHANGE`, `FOR UPDATE`). `requireAccess` picks `KEEP` for anything above VIEWER. **Say it yourself for:** a read that needs EDITOR or OWNER (`NONE`), a write viewers can do (`KEEP`), a change to the `checklists` row (`CHANGE`). Never update the `checklists` row under `KEEP` (#36, 2026-12-31) | Otherwise someone could be handed a list that was just archived or deleted, and two edits at once undid each other. Updating under the shared lock deadlocks when two requests do it |
| Lock order | Any transaction that changes a member's data takes its locks in this order: **the list row first** (`requireAccess` does it for every write, `addOrRestore` for joining; see "Archive or delete at the same moment"), then member rows (sorted by user id when there are several), then item rows, then reward requests, then invitations. The removal already does this (member row, then items, then requests, then invitations). Accepting an invite locks the list, the member row if there is one, then the invitation (`lockPendingById`) before checking it (#41). A transfer locks the owner's and the target's member rows with `FOR UPDATE` (`ChecklistMemberRepository.lockMembers`) before changing either. A tick that awards stars locks its assignees' member rows before ticking the item; reject and cancel lock the requester's member row before the targeted request update. Anything that changes `star_balance` does it with **one targeted `UPDATE`** (saving a request: `SET star_balance = star_balance - cost WHERE removed_at IS NULL AND star_balance >= cost`, 404 or 409 if no row), never `FOR SHARE` followed by an update. `FOR SHARE` is only for checks that don't change the member row, like assigning (decided 2026-11-09, PR #33 re-review) | Two requests taking the same rows in opposite orders deadlock, and Postgres turns that into a 500 for one of them; `FOR SHARE` then `UPDATE` deadlocks on a double tap |
| Join date on rejoin | A rejoin resets `joined_at` to the rejoin time, so the members list shows and sorts by when they came back. The column stays `updatable = false` on the entity; only `ChecklistMemberRepository.restoreRemoved` (used by `addOrRestore`) changes it. The first join date isn't kept: **if a feature ever needs it, add a separate first-joined column before going live** (decided 2026-10-30, PR #22 review) | To other members, someone who comes back is joining again. Nothing else uses the date, and there's no real data to lose yet |
| Changing a role | Only between EDITOR and VIEWER; the response is the updated member in the members-list shape. Asking for OWNER, or a missing or unknown role, is 400, checked before permissions. A target who isn't an active member gets 404 "Member not found" ("Checklist not found" stays for the caller's own access); the owner's role → 409. Setting the same role changes nothing and isn't audited; a super admin's real change is audited as `CHANGE_MEMBER_ROLE` with `userId=…, from=…, to=…` (decided 2026-11-07, #4) | Ownership only moves by transfer. The different 404 messages tell the app which thing was missing, and stop a missing route from passing the tests |
| Writing one member column | Change a member's row with a **targeted `UPDATE`** of just the column(s) that change, with the conditions in its `WHERE` (e.g. `removed_at IS NULL`), not by setting a field on the entity. `ChecklistMember` has no `@Version` or `@DynamicUpdate`, so saving the entity writes the whole row back and can undo a leave or star change made at the same moment. If the update matches no row, read the row fresh to pick 404 or 409 (`refresh` throws if the row is gone). Example: `ChecklistMemberRepository.updateRole` (PR #23 review, 2026-11-07) | Found in review: a role change could bring back someone who just left, or wipe stars they just earned. Applies to #9, #11 and the stars code too |
| Enums in request bodies | **By name only**: `spring.jackson.datatype.enum.fail-on-numbers-for-enums: true` (Jackson 3 moved the setting to `EnumFeature`; the Jackson 2 key `spring.jackson.deserialization.…` stops the app starting). A number or `"1"` gets 400 (PR #23 review, 2026-11-07) | By default Jackson reads a number as the enum's position, so `{"role": 1}` quietly meant EDITOR |
| Ownership | Transfer to any active member, immediately, no accept step; the old owner becomes an editor. The owner can't leave or be removed until they transfer. Only the owner changes roles or removes members. **A transfer to someone who already owns the maximum (200) lists is refused with 409** (decided 2026-10-23). The answer is **200 with the members list** as the caller now sees it, so an old owner gets no emails. Transferring to yourself (or a super admin to the current owner) is 400. The transfer locks the owner's and the target's member rows (see "Lock order") and checks them again, so a second transfer at the same moment gets **403** (a super admin's gets 409 "Ownership was just transferred. Try again.") and a target who just left gets 404 (decided 2026-12-26, #12) | A list always has exactly one owner |
| Owned-lists limit race | Two transfers to the same person on different lists at the same moment (or a transfer and their own new list) can take them **one or two over** the 200-list limit. Accepted, no lock (decided 2026-12-26, #12) | The limit guards against abuse, not exact counts; being one or two over does no harm. Locking would need their `users` row in every transfer and every create |
| Other notifications (later) | Invite received; reward request (to owners and editors); request approved or rejected; team finished (everyone gets the bonus) | Agreed as good ideas, not in V1 |

## Data model

There are 16 tables. The database enforces the key rules itself, so a bug in the API can't break them. All IDs are UUIDs and all timestamps are `timestamptz`. The SQL is in `src/main/resources/db/migration/V1__initial_schema.sql`.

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
| --- | --- |
| `users` | One row per person, created on first sign-in. `platform_role` is `USER` or `SUPER_ADMIN` |
| `checklists` | A list. `time_zone`, team streak, `archived_at` (soft delete) |
| `checklist_schedules` | How a list repeats. **No row = a one-time list** |
| `checklist_members` | Who's in a list, their role, plus cached `star_balance`, `current_streak`, `longest_streak` |
| `checklist_invitations` | The invite inbox, matched by email |
| `checklist_invitation_repeats` | Who repeated an invite that was already pending, so it shows in their list too |
| `checklist_items`, `item_assignees` | The **template**: items and their default assignees |
| `checklist_occurrences` | One per date the list is due: `occurrence_date`, `due_at`, `status` (`OPEN`/`CLOSED`) |
| `occurrence_items`, `occurrence_item_assignees` | That occurrence's copy of the items; ticking happens here |
| `occurrence_member_results` | How each person did: items assigned and done, stars awarded, streak after |
| `rewards` | Title, description, star cost, active flag, soft delete |
| `reward_redemptions` | Requests to spend stars: `PENDING` → `APPROVED` / `REJECTED` / `CANCELLED`. The cost is copied at request time |
| `star_transactions` | **The ledger**: every star earned, spent, refunded or adjusted |
| `admin_audit_log` | Changes a super admin made to other people's data |

| Rule | How it's enforced |
| --- | --- |
| One owner per list | Partial unique index on `checklist_members` where `role = 'OWNER'` |
| No duplicate pending invites | Partial unique index on (`checklist_id`, `invitee_email`) where `status = 'PENDING'` |
| Assignees must be list members | Composite foreign keys from both assignee tables to `checklist_members`; removing a member unassigns them |
| One occurrence per list per date | Unique (`checklist_id`, `occurrence_date`) |
| Schedules are valid | CHECKs: weekly needs at least one weekday; monthly uses a date **or** an "Nth weekday", never both; `ends_on` ≥ `starts_on` |
| First person to complete an item wins | `UPDATE … WHERE completed_at IS NULL`; exactly one caller gets 1 row updated |
| No silent overwrites | `version` column on occurrence items (JPA `@Version`) |
| Stars awarded at most once per person per occurrence | Partial unique index on `star_transactions` (occurrence, user, type) for rows that aren't voided |
| A redemption is charged once and refunded at most once | Unique (`redemption_id`, `type`) |
| Balances never go negative | `CHECK (star_balance >= 0)` |
| Adjustments have a reason and an author | CHECK on `star_transactions` |
| Reward costs are 1–100,000 stars | CHECK |
| Emails are lowercase | CHECK constraints on `users.email` and `checklist_invitations.invitee_email` |
| `updated_at` stays correct, even for edits made directly in SQL | Database triggers |

## Members API

Planned 2026-10-22 as [GitHub issues #1–#13](https://github.com/munl/MyCheckList/issues) (milestone "V1 API"), built in this order:

| # | Ticket |
| --- | --- |
| [#1](https://github.com/munl/MyCheckList/issues/1) | Setup: move shared test helpers into `support/` |
| [#2](https://github.com/munl/MyCheckList/issues/2) / [#3](https://github.com/munl/MyCheckList/issues/3) | Removed members lose access (`removed_at`): tests / build |
| [#6](https://github.com/munl/MyCheckList/issues/6) / [#7](https://github.com/munl/MyCheckList/issues/7) | List members: tests / build |
| [#20](https://github.com/munl/MyCheckList/issues/20) / [#21](https://github.com/munl/MyCheckList/issues/21) | Super admins can't be on lists: tests / build (added 2026-10-30) |
| [#4](https://github.com/munl/MyCheckList/issues/4) / [#5](https://github.com/munl/MyCheckList/issues/5) | Change a member's role: tests / build |
| [#8](https://github.com/munl/MyCheckList/issues/8) / [#9](https://github.com/munl/MyCheckList/issues/9) | Remove a member, and leave: tests / build |
| [#10](https://github.com/munl/MyCheckList/issues/10) / [#11](https://github.com/munl/MyCheckList/issues/11) | Clean-up when a member is removed: tests / build |
| [#12](https://github.com/munl/MyCheckList/issues/12) / [#13](https://github.com/munl/MyCheckList/issues/13) | Transfer ownership: tests / build |

| Endpoint | Who | Notes |
| --- | --- | --- |
| `GET /api/checklists/{id}/members` | VIEWER+ | Active members: `userId`, `displayName`, `photoUrl`, `role`, `joinedAt`, `starBalance`, `currentStreak`, `longestStreak` (a missing name or photo is `null`). The owner first, then by join date, ties by `userId`. Emails only for the owner and super admin; editors and viewers get no `email` key at all. A super admin reading it isn't audited |
| `PATCH /api/checklists/{id}/members/{userId}` | OWNER | `{role}`: EDITOR or VIEWER only (OWNER, missing or unknown → 400, before permissions). Returns the updated member (with `email`). Target not an active member → 404 "Member not found"; the owner → 409. Same role: nothing changes, not audited. Super admin changes audited as `CHANGE_MEMBER_ROLE` (built in #5, PR #23) |
| `DELETE /api/checklists/{id}/members/{userId}` | OWNER | 204, no body. Soft removal (`removed_at`, by a targeted `UPDATE`) plus the clean-up in "Removing members" (#11, PR #33). Editor or viewer → 403; archived → 409; target not an active member → 404 "Member not found"; the owner → 409 "The owner can't be removed. Transfer ownership instead." Super admin removals audited as `REMOVE_MEMBER` with `userId=…, role=…` (built in #9, PR #31) |
| `POST /api/checklists/{id}/leave` | EDITOR, VIEWER | 204, no body. Works on archived lists. The owner → 409 "The owner can't leave. Transfer ownership first."; a super admin (never a member) → 404 "Member not found"; never audited. Same clean-up as a removal. Leaving your last list makes someone in `APP_SUPER_ADMIN_EMAILS` a super admin on their next request (built in #9, PR #31) |
| `POST /api/checklists/{id}/transfer-ownership` | OWNER | `{userId}` of any active editor or viewer; they become OWNER and the old owner EDITOR, at once (stars, streaks and join dates unchanged). Returns 200 with the members list as the caller now sees it. Missing or unreadable `userId` → 400 (before permissions); editor or viewer → 403; archived → 409; target not an active member (a super admin included) → 404 "Member not found"; the current owner → 400; target already owns 200 lists → 409 "They already own the maximum number of lists". Super admin transfers audited as `TRANSFER_OWNERSHIP` with `from=…, to=…` (built in #13, PR #35) |

On archived lists only viewing and leaving work; other member changes return 409. That includes joining: `MemberService.addOrRestore` gives 409 on an archived list (for everyone, super admins included; unarchive first) and 404 if the list doesn't exist. A super admin can do everything, audited, but is never a member: creating a list or `addOrRestore` with a super admin gives 403 (built in #21, PR #28). Stars a removed member already earned today are kept (confirmed 2026-10-23).

## Invitations API

Planned 2026-12-29 as three test/build pairs, in this order:

| # | Ticket |
| --- | --- |
| [#38](https://github.com/munl/MyCheckList/issues/38) / [#39](https://github.com/munl/MyCheckList/issues/39) | Send, list and revoke: tests / build. Done (PR #44) |
| [#45](https://github.com/munl/MyCheckList/issues/45) / [#46](https://github.com/munl/MyCheckList/issues/46) | Show who revoked an invite, and don't name super admins: tests / build (added 2026-12-29). Done (PR #47) |
| [#36](https://github.com/munl/MyCheckList/issues/36) | First, because accepting an invite needs it: changes at the same moment as an archive or delete. Done (PR #48) |
| [#40](https://github.com/munl/MyCheckList/issues/40) / [#41](https://github.com/munl/MyCheckList/issues/41) | Inbox, accept and decline: tests / build. Also fixes [#17](https://github.com/munl/MyCheckList/issues/17). Done (PR #49) |
| [#42](https://github.com/munl/MyCheckList/issues/42) / [#43](https://github.com/munl/MyCheckList/issues/43) | Clear emails from old invites: tests / build |

The rules are in the tickets and in Decisions. All of these are built:

| Endpoint | Who | Ticket |
| --- | --- | --- |
| `POST /api/checklists/{id}/invitations` | EDITOR+ (only the owner can invite editors) | #39 |
| `GET /api/checklists/{id}/invitations` | EDITOR+ (editors see only the ones they sent or repeated, and who revoked them) | #39, #46 |
| `DELETE /api/checklists/{id}/invitations/{invitationId}` | EDITOR+ (editors only their own) | #39 |
| `GET /api/me/invitations` | Any user with a verified email | #41 |
| `POST /api/me/invitations/{invitationId}/accept` and `/decline` | The invitee | #41 |

## Repeating lists

`checklist_schedules` stores a subset of the calendar-standard repeat rule (RFC 5545):

| Example | `frequency` | Other fields |
| --- | --- | --- |
| Every day | `DAILY` | `repeat_interval = 1` |
| Every 3 days | `DAILY` | `repeat_interval = 3` |
| Mon, Wed, Sat | `WEEKLY` | `weekday_mask = 37` (Mon 1 + Wed 4 + Sat 32) |
| Every other Friday | `WEEKLY` | `repeat_interval = 2`, `weekday_mask = 16` |
| 15th of each month | `MONTHLY` | `month_day = 15` |
| Last Friday of the month | `MONTHLY` | `month_week = -1`, `month_weekday = 5` |
| …for 12 times / until a date | any | `max_occurrences = 12` / `ends_on` |

The weekday bits are Mon=1, Tue=2, Wed=4, Thu=8, Fri=16, Sat=32, Sun=64. In Kotlin, use `ChecklistSchedule.maskOf(MONDAY, WEDNESDAY, SATURDAY)`.

**Lifecycle of an occurrence**

1. **Created lazily**, the first time someone opens or ticks the list on a due day. Items and assignees are copied from the template. No one opens it means no row; the day still counts as missed for streaks.
2. **Open:** items are ticked. Stars are awarded instantly when a person's last item is done, and voided if an item is unticked.
3. **Closed** at `due_at` (the next midnight in the list's zone) by a scheduled job, which settles the results:
   - Each person who finished: their streak goes up by 1.
   - Each person with items who didn't finish: their streak resets to 0.
   - People with no items: no change.
   - Team streak: +1 if everyone with items finished, otherwise reset to 0.
4. Closed occurrences are read-only history.
5. **Compacted** after 90 days: the item copies are deleted and `compacted_at` is set. The occurrence row (with `item_count` and `completed_item_count`), the member results and the star ledger stay.

Opening a list or ticking an item updates `checklists.last_activity_at`. If a repeating list has had no activity for 14 days, `checklist_schedules.paused_at` is set and no occurrences are created until someone opens it again.

## Stars and rewards

**Stars per occurrence** (tiers kept in config so they can be tuned):

| Streak (consecutive completed occurrences, including this one) | Your stars | Team bonus (each member who had items) |
| --- | --- | --- |
| 1–6 | 1★ | +1★ |
| 7–13 | 2★ | +2★ |
| 14–29 | 3★ | +3★ (cap) |
| 30+ | 4★ (cap) | +3★ |

The most anyone can earn per occurrence is 7★. Example: on day 10 of your streak and day 8 of the team's, you get 2★ + 2★ = 4★.

**Balance:** the ledger (`star_transactions`) is the source of truth. `checklist_members.star_balance` is a cached sum, updated in the same transaction as each ledger row.

| Ledger `type` | `amount` | When |
| --- | --- | --- |
| `DAILY_COMPLETION` | +1 to +4 | Your last item is done. Voided if an item is unticked before midnight |
| `TEAM_BONUS` | +1 to +3 | The whole team finished |
| `ADJUSTMENT` | ± | An owner or editor adds or removes stars, with a reason |
| `REDEMPTION` | − cost | A reward is requested (the stars are held) |
| `REDEMPTION_REFUND` | + cost | The request is rejected or cancelled |

**Redemption flow:** request (needs `star_balance` ≥ cost; stars are held) → an owner or editor who isn't the requester approves (stays spent) or rejects (refunded). The requester can cancel while it's pending (refunded). If there's only one owner or editor on the list, they can approve their own request.

## What's in the repo

The source code is under `src/main/kotlin/com/mychecklist/`, organized **by feature**. Every feature has the same `api/` (controllers + DTOs), `domain/` (entities, one per file) and `data/` (repositories) folders, with its service at the feature root. The README has the full tree and rules.

| Path | What it does |
| --- | --- |
| `build.gradle.kts`, `settings.gradle.kts`, `gradlew` | Build setup: dependencies, the Kotlin and Spring plugins, the Java 21 toolchain |
| `resources/application.yml` | Settings: database URL, Firebase token checks, health endpoints. Each can be overridden with an env var |
| `resources/db/migration/V1__initial_schema.sql` | All 16 tables, constraints, indexes and `updated_at` triggers |
| `config/` | `SecurityConfig` (every `/api/**` request needs a Firebase token), `AppProperties`, `WebConfig`, `ClockConfig` (the app's `Clock`; inject it where tests need to control time) |
| `common/error/` | `NotFound` / `Forbidden` / `Conflict` / `BadRequest` exceptions, turned into problem JSON |
| `common/EmailMasking.kt` | `maskEmail` (`j***@gmail.com`): use it whenever a log mentions an email |
| `user/` | `UserService` (token → user row and role; an email in `APP_SUPER_ADMIN_EMAILS` stays `USER` while still on a list, with a masked warning at most once a day; an unverified email gets 403), `@CurrentUser`; `api/` `GET /api/me`; `domain/` `User`; `data/` `UserRepository` |
| `checklist/` | `ChecklistAccessService` (**the permission check**: every checklist, member, invite, item and reward operation must call `requireAccess`), `ChecklistService`; `api/` controller and DTOs; `domain/` `Checklist`, `ChecklistMember` (with star and streak totals and `removedAt`), `MemberRole`; `data/` `ChecklistMemberRepository`. The member entity stays here because the permission check relies on it |
| `member/` | `MemberService` (`addOrRestore`: **the only way to add someone to a list**; restores a removed member's row; super admins get 403). `list` (the members endpoint, two queries however many members), `changeRole`, `remove` and `leave` (both set `removed_at` via `ChecklistMemberRepository.markRemoved`, then `cleanUpAfterRemoval`), `transferOwnership` (`lockMembers`, then `demoteOwner` before `promoteToOwner`). `api/` `MemberController` (based at `/api/checklists/{id}`: `/members…`, `/leave` and `/transfer-ownership`), `MemberDtos` (decided 2026-10-30) |
| `invitation/` | `InvitationService` (`send`, `list`, `revoke`, and for the invited person `inbox`, `accept`, `decline`); `api/` `InvitationController`, `InboxController`, `InvitationDtos`; `data/` `ChecklistInvitationRepository` (`lockPending`, `insertIfNonePending`, `changeRole`, `recordRepeat`, `findShownToEditor`, and `revokePendingFor`, used when a member leaves) |
| `item/`, `schedule/` | Entities and repositories for template items and assignees (`ItemAssigneeRepository.deleteForMember`), and repeat rules |
| `occurrence/` | Occurrences, their item copies and assignees, member results; `OccurrenceItemRepository.completeIfOpen` (first one wins); `OccurrenceItemAssigneeRepository.deleteUnfinishedOnOpenDays` (locks the open-day items first) |
| `stars/`, `reward/` | The star ledger; rewards and redemptions (`RewardRedemptionRepository.cancelPendingAndRefund`: cancel, refund row and balance in one statement) |
| `admin/` | `AdminAuditService` (audit rows), `GET /api/admin/users` |
| `src/test/.../SchemaAndUserSyncTest.kt` | Schema, user sync, "first one wins" with a helper, schedule weekdays, award-once tests |
| `src/test/.../checklist/ChecklistApiTest.kt` | API tests: each role, super admin, archived lists, validation, time zones, 401 |
| `src/test/.../checklist/RemovedMemberAccessTest.kt` | Removed members: 404 on reads and writes, gone from their lists (active and archived), not in `memberCount`, one-owner index and owned-lists limit |
| `src/test/.../member/MemberRejoinTest.kt` | `addOrRestore`: rejoin keeps stars, active members unchanged, no OWNER, archived (409) and missing (404) lists |
| `src/test/.../member/ListMembersTest.kt` | `GET /api/checklists/{id}/members` (#6): fields, order, removed members, emails by role, archived lists, 404s, super admin |
| `src/test/.../member/ChangeMemberRoleTest.kt` | `PATCH /api/checklists/{id}/members/{userId}` (#4): roles, bad bodies, 404/409, audit, overlaps with a transfer or a leave |
| `src/test/.../member/RemovalCleanupTest.kt` | Clean-up on removal (#10): template and open-day assignments, finished items and closed days kept, pending requests cancelled and refunded, what stays untouched, overlaps with a tick and an untick |
| `src/test/.../member/RemoveAndLeaveTest.kt` | Remove a member and leave (#8): 204s, rows kept with stars, 403/404/409, archived lists, audit, super admin promotion after leaving the last list, overlaps with another leave |
| `src/test/.../member/TransferOwnershipTest.kt` | Transfer ownership (#12): roles after, the members-list response, bad bodies, 403/404/409/400, archived lists, the 200-list limit both ways, audit, and overlaps (held row locks on a second connection) with another transfer, a role change (#24), a leave and a removal |
| `src/test/.../member/SuperAdminNotOnListsTest.kt` | Super admins and lists (#20): 403 on create and join, staying `USER` while on a list, the once-a-day masked warning, promotion after leaving |
| `src/test/.../invitation/SendAndRevokeInvitationsTest.kt` | Send, list and revoke invitations (#38): who can do what, what an editor or owner can find out, repeats, expiry, the 50 limit, clean-up on leaving, audit, and the same invite twice at once |
| `src/test/.../invitation/RevokedInvitationsTest.kt` | What an editor sees after an invite is revoked, and super admins not being named (#45) |
| `src/test/.../invitation/InvitationInboxTest.kt` | The inbox, accepting and declining (#40), including double taps, and an accept at the same moment as a revoke, archive or delete |
| `src/test/.../user/VerifiedEmailTest.kt` | An unverified email gets 403 everywhere and saves nothing (#40) |
| `src/test/.../support/` | `TestcontainersConfig` (shared throwaway Postgres), `TestUsers.kt` (`signedIn`, `superAdmin`), `TestChecklists` (`createList`, `addMember`, `userId`, `insertOwnerRow`, `addMemberBeforePromotion`), `TestClock` (a clock tests move forward by hand), `OverlappingRequests` (runs a request while another is part-way through) |
| `Dockerfile`, `docker-compose.yml`, `k8s/` | Container image, local Postgres 17, Kubernetes manifests |
| `.claude/skills/review-pr/SKILL.md` | The `/review-pr` skill: the risk review on an open PR (see [How we work on a ticket](#how-we-work-on-a-ticket)) |
| `scripts/create-github-issues.sh` | Creates the V1 backlog as GitHub issues (`gh` CLI). Tickets are on hold for now |

**Endpoints so far**

| Endpoint | Who can call it |
| --- | --- |
| `GET /actuator/health` (plus `/liveness` and `/readiness`) | Anyone |
| `GET /api/me` | Any signed-in user; the first call creates their user row |
| `GET /api/admin/users` | Super admin only |
| `POST /api/checklists` | Any signed-in user (they become OWNER); super admins get 403. Body: `title`, `description?`, `timeZone?` |
| `GET /api/checklists` (`?archived=true`) | Any user; returns only lists they're a member of |
| `GET /api/checklists/{id}` | VIEWER or higher |
| `PATCH /api/checklists/{id}` | EDITOR or higher (`title`, `description`, `timeZone`) |
| `POST /api/checklists/{id}/archive` and `/unarchive` | OWNER |
| `DELETE /api/checklists/{id}?confirm=true` | OWNER |
| `GET /api/checklists/{id}/members` | VIEWER or higher. Emails only for the owner and super admins |
| `PATCH /api/checklists/{id}/members/{userId}` | OWNER. Body: `role` (`EDITOR` or `VIEWER`) |
| `DELETE /api/checklists/{id}/members/{userId}` | OWNER (204) |
| `POST /api/checklists/{id}/leave` | EDITOR or VIEWER, archived lists too (204) |
| `POST` and `GET /api/checklists/{id}/invitations`, `DELETE …/invitations/{invitationId}` | EDITOR or higher (see [Invitations API](#invitations-api)) |

## How to run it

Docker Desktop must be running for all of these. Kubernetes is only needed for the last one.

```bash
# Tests (Testcontainers starts a throwaway Postgres, then deletes it)
./gradlew test

# Day-to-day development
docker compose up -d db
export APP_SUPER_ADMIN_EMAILS=admin@example.com   # optional; ONLY emails that will never use the app
./gradlew bootRun

# Everything in Docker
docker compose up --build

# Kubernetes (Docker Desktop > Settings > Kubernetes > Enable). Set APP_SUPER_ADMIN_EMAILS in k8s/api.yaml first
docker build -t mychecklist-api:dev .
kubectl apply -k k8s/
curl http://localhost:30080/actuator/health

# Wipe local data and start fresh
docker compose down -v        # or: kubectl delete -k k8s/
```

To call the API, get an ID token in the app with `Firebase.auth.currentUser?.getIdToken(false)`, then send it as `Authorization: Bearer <token>`.

## Roadmap

- [x] Plan the data model and roles
- [x] Scaffold the project: schema, auth, Docker, Kubernetes, tests
- [x] Push to GitHub
- [x] **Authorization layer:** `ChecklistAccessService`, `@CurrentUser`, problem-detail errors, validation, admin audit
- [x] **Checklists API:** create, list mine, get, rename, archive, unarchive, delete (14 tests passed)
- [x] **Schema for repeating lists, stars and rewards** (schedules, occurrences, results, ledger, rewards, redemptions) and its entities
- [x] Run `./gradlew test` on the new schema: 16 of 16 pass
- [x] Reorganize the code into feature packages (`api/`, `domain/`, `data/`); 16 of 16 tests pass
- [ ] Set up Firebase Google sign-in and test `/api/me` with a real token (in progress)
- [x] Plan the Members API and create its tickets (#1–#13)
- [x] **Members API:** list, change role, remove, leave, transfer ownership (#1–#13). Done: #1 (PR #14), #2/#3 (PR #16), #6/#7 (PR #22), #4/#5 (PR #23), #20/#21 (PR #28), #8/#9 (PR #31), #10/#11 (PR #33), #12/#13 and #24 (PR #35)
- [x] Plan the Invitations API and create its tickets (#38–#43)
- [ ] **Invitations API:** invite by email, inbox, accept or decline, revoke, clear old emails (#38–#43). Done: #38/#39 (PR #44), #45/#46 (PR #47), #36 (PR #48), #40/#41 (PR #49)
- [ ] **Schedule API:** set, change or remove a list's repeat rule, and preview its next dates
- [ ] **Items and Occurrences API:** template items (add, edit, reorder, assign); today's occurrence (get or create, tick and untick, "my items" and "unassigned" filters); history
- [ ] **Stars engine:** instant awards and voids, streak and team-bonus tiers from config, a midnight job that closes occurrences and settles streaks (including due days with no occurrence = missed, and paused days = skipped)
- [ ] **Housekeeping jobs:** nightly compaction of occurrences older than 90 days; auto-pause repeating lists inactive for 14 days
- [ ] **Rewards API:** create, edit, change cost, deactivate, delete; request, approve, reject, cancel redemptions; manual adjustments; star history
- [ ] **Admin API:** edit or delete anything, with every change written to the audit log
- [ ] **Push notifications (V1):** FCM setup (service account as a secret), device token register and unregister, notification preferences, the streak-at-risk job (3 hours before the list's deadline, quiet hours in the person's zone, once per day)
- [ ] Later notifications: invite received, your role changed, reward request, request approved or rejected, team finished
- [ ] Later: invite emails through Resend (needs our own domain)
- [x] Code review workflow: the `/review-pr` skill
- [ ] CI (GitHub Actions) and Dependabot. CI done: the **Tests** check runs on every PR and push to `main`, and must pass before merging (PR #19)
- [ ] API docs (OpenAPI/Swagger) for the mobile client, with [#26](https://github.com/munl/MyCheckList/issues/26) (say which field is wrong) done before the app calls the API in earnest
- [ ] Security hardening, then deploy online: Neon plus a container host

**Open questions**

- ~~Should invites send a real email in V1?~~ Decided 2026-10-21: inbox only in V1, Resend email later (see Decisions)
- ~~Should star tiers be configurable per list?~~ Decided 2026-10-21: global only; the app suggests reward costs by size
- ~~Notifications: push "your streak is at risk" reminders?~~ Decided 2026-10-21: yes in V1, using FCM, 3 hours before the list's deadline; other notifications later
- Later: should items support an `EACH` completion mode, where every assignee ticks their own copy?
- Later: real-time updates (WebSockets or SSE), or does the app refresh when the user pulls down?

## Session log

| Date | What was done |
| --- | --- |
| 2026-12-31 (later) | Merged PR #48 (#36); `/review-pr` found no risks. Did #40/#41 (inbox, accept, decline, verified emails) on branch `40-41-invite-inbox`. Wrote `InvitationInboxTest` and `VerifiedEmailTest` (42 runs): with no code 41 failed and 1 already passed; committed them switched off (`2c3e166`). Three older tests signed in unverified to set up, so they now add the user directly. Built #41 (`4413882`), with #17 fixed in `addOrRestore`. No #40 test was changed for the build. 321 of 321 pass. Agreed with Jian that invites don't change a member's role (new roadmap line: a "your role changed" notification). Opened PR #49 and ran `/review-pr`: no 🔴 or 🟡. It pointed out that a removed editor's invites still work; dropped and recorded as a decision. Merged PR #49, closing #40, #41 and #17. Added how to test with a real token to the README |
| 2026-12-31 | Did #36 (changes at the same moment as an archive or delete) on branch `36-lock-list-on-writes`. Wrote `ArchiveOrDeleteOverlapTest` (27 runs): with no code 22 failed and 5 already passed; committed them switched off (`d3baad5`). Built it (`a162e6a`): `requireAccess` and `addOrRestore` lock the list row first, with a new `ListLock`. The tests also showed that two edits at once undid each other; fixed by the same lock. Removed one `ChangeMemberRoleTest` test, agreed with Jian: its fake delete took locks in an order the app no longer can. 279 of 279 pass. Agreed the open questions in #40, and that the whole app needs a verified email (see Decisions; to be built in #40/#41). Removed the link to the shareable copy of this file |
| 2026-12-29 | Planned the Invitations API with Jian and created #38–#43. New decisions: a verified email is needed for invites; an invite to a super admin is saved but hidden (it used to save nothing, which the pending list would have given away); inviting a current member is a 409 for the owner but looks normal to an editor; leaving or being removed revokes pending invites to that person; 50 pending invites per list. Put #36 before accepting invites. On branch `38-39-send-list-revoke-invitations`, wrote `SendAndRevokeInvitationsTest` (28 tests, 39 runs), confirmed all 39 fail with the tests switched on (the endpoints don't exist), and switched them off. Then built #39: `InvitationService` and its three endpoints, a `checklist_invitation_repeats` table in V1 (there's still no database we keep), and the clean-up in `MemberService.cleanUpAfterRemoval`. No test was changed. 225 of 225 pass. Opened PR #44 and ran `/review-pr`: no 🔴, 2 🟡. Fixed: an invite sent while the same one was being revoked was lost but still got 204 (now the pending invite is locked first); with it, the owner inviting again with another role now changes the pending invite, which replaced the "always ignored" rule and changed two tests. Dropped and recorded: the hint when a member leaves. The short re-review found 1 more 🟡, fixed: an editor's revoke could cancel an invite the owner was taking over at that moment (now revoke locks the invite before checking who sent it). 233 of 233 pass. Then agreed that editors should see when and by whom an invite was revoked, and that super admins aren't named on invites, and created #45/#46 for both. Merged PR #44 (on 2026-12-29), closing #38 and #39. On branch `45-46-show-who-revoked`, wrote `RevokedInvitationsTest` (13 tests, 17 runs): with them on, 16 runs fail and 1 already passes (your own revoked invite disappears); switched them off until #46. Changed one test in `SendAndRevokeInvitationsTest` that expected a revoked invite to vanish for everyone. Built #46: `revoked_by` and `revoked_by_role` on `checklist_invitations` (in V1, still no database we keep), and `findShownToEditor` for the editor's list. 250 of 250 pass. Opened PR #47 and ran `/review-pr`: no 🔴, 2 🟡, both fixed: an invite that had already expired came back as "revoked" when the person left; and hiding a super admin's name depended on their role today instead of when they sent the invite (new `invited_by_role` column in V1). The short re-review found nothing new. 253 of 253 pass. Merged PR #47 (on 2026-12-29), closing #45 and #46. Next: #36 |
| 2026-12-26 | Did #12/#13 (transfer ownership) on branch `12-13-transfer-ownership`. Agreed the details: the answer is 200 with the members list; the second of two transfers at the same moment gets 403; the race on the 200-list limit is accepted (new decision "Owned-lists limit race"). Wrote `TransferOwnershipTest` (32 tests, 36 runs): with no code, 34 runs failed (no endpoint) and the 2 that check a leave or removal during a transfer already passed; committed them switched off (`497ff49`). Built #13 (`f922e47`): `MemberService.transferOwnership` locks the owner's and the target's member rows (`lockMembers`, `FOR UPDATE`, sorted by user id), checks them again, checks the limit, then `demoteOwner` before `promoteToOwner`; added a test for a super admin's transfer at the same moment (409). Opened PR #35 and ran `/review-pr`: no 🔴, 1 🟡, moved to backlog as #36 (an archive or delete at the same moment as a member change; same gap in every member change, so to be fixed once in `requireAccess`). Added the #24 test (a role change saving first during a transfer still leaves one owner; the other order was already tested), checked all 6 overlap tests really wait on a lock (`32970cc`). 186 of 186 pass. Merged PR #35 (on 2026-12-26), closing #12, #13 and #24; **the Members API is done**. Set up this Mac to run the tests (Temurin 21; Docker Desktop with its CLI installed for the whole system and the default socket on). Commits now use munl's GitHub noreply address (set for this repo only) |
| 2026-11-09 (later) | Did #10/#11 (clean-up when a member is removed or leaves) on branch `10-11-member-removal-cleanup`. Agreed the details: on open days only **unfinished** items lose them (finished items keep them); **every** open day is cleaned up; a cancelled request's `decided_by` and its refund's `created_by` are whoever caused the removal, reason "Member removed" or "Left the list". Updated issue #10, with a note for the stars engine. Wrote `RemovalCleanupTest` (14 tests, 22 runs): with no code the 9 runs that expect a change failed and the 13 that check what stays passed; committed them switched off. Built #11: `MemberService.cleanUpAfterRemoval` after `markRemoved`, with `ItemAssigneeRepository.deleteForMember`, `OccurrenceItemAssigneeRepository.deleteUnfinishedOnOpenDays` and `RewardRedemptionRepository.cancelPendingAndRefund` (cancel, refund row and balance in one statement). 146 of 146 pass. Opened PR #33 and ran `/review-pr`: no 🔴, 5 🟡, all fixed. 1–4 are rules for code not built yet, recorded as decisions (`893fbad`: "Removed members and stars", "Reward request status", more in "Assigning"); 5, a tick at the same moment as a removal lost who did the work (`e329e7a`: lock the items first, overlap test). The short re-review found 4 more 🟡, all fixed: three deadlocks in the planned lock order (`f6288b1`: new "Lock order" decision) and the mirror race, an untick at the same moment (`f451145`: lock all their open-day items, then decide "unfinished", in a `MATERIALIZED` CTE because Postgres otherwise moved the filter before the lock; mirror overlap test). 148 of 148 pass. Merged PR #33 (on 2026-11-09) |
| 2026-11-09 | Did #8/#9 (remove a member, and leave) on branch `8-9-remove-member-and-leave`. Agreed the details: both answer 204 with no body; a super admin's remove is audited as `REMOVE_MEMBER` with `userId=…, role=…` (owner removals and leaving aren't audited); a super admin calling leave gets 404 "Member not found"; the 409 wording "The owner can't be removed. Transfer ownership instead." and "The owner can't leave. Transfer ownership first.". Updated issue #8. Wrote `RemoveAndLeaveTest` (34 tests), confirmed all 34 fail with the tests switched on (the routes didn't exist), and committed them switched off. Built #9: `MemberService.remove` and `leave`, a targeted `ChecklistMemberRepository.markRemoved` (only `removed_at`, following "Writing one member column"), and the two routes; `MemberController` now starts at `/api/checklists/{id}` so `/leave` sits next to `/members` (existing URLs unchanged). 122 of 122 tests pass. Opened PR #31 and ran `/review-pr`: no 🔴 risks, 1 🟡 fixed: the "update matched no row" fallback had no tests (`667abed`: overlap tests for a remove racing a leave and a leave racing a leave, both 404; checked they fail if the re-read uses the stale row). The short re-review found no new risks. The "became the owner in the meantime" case is left for #12. 124 of 124 tests pass. Merged PR #31 (on 2026-11-09) |
| 2026-11-08 | Did #20/#21 (super admins can't be on lists) on branch `20-21-super-admins-not-on-lists`. Agreed that someone whose email is in the setting but who is still on a list is a normal user while they wait and can still create and join lists: only someone whose role is already `SUPER_ADMIN` is blocked (a super admin offer in the invite inbox was considered and turned down: invitations belong to a list, and admin emails are separate accounts added by hand). Wrote `SuperAdminNotOnListsTest` first (6 rule tests failed for the right reasons; "can still see any list" already passed). Built #21: `ChecklistService.create` and `MemberService.addOrRestore` give 403 "Super admins can't own or join lists"; `UserService.syncFromToken` keeps a listed email `USER` while they have an active membership, with a masked warning (new `maskEmail` helper). The role is checked on every request, so the warning is now logged at most once a day per person (kept in memory, no database change); added an app-wide `Clock` bean and `TestClock` for that test. Added "***NOTE*** ONLY use emails that will NEVER use the checklist app" wherever `APP_SUPER_ADMIN_EMAILS` is set (`application.yml`, `k8s/api.yaml`, `docker-compose.yml`, README); the old examples said to use your own Google email. 88 of 88 tests pass. Opened PR #28 and ran `/review-pr`: no 🔴 risks, 2 🟡 both dropped. The promotion race (promoted at the same moment as joining a list) is accepted and recorded as "Super admin promotion race"; the archived-list case is covered by #9 (leaving works on archived lists), and #8 got a new rule that leaving your last list promotes you. Merged PR #28 (on 2026-11-09 UTC), then PR #29 (this file), and synced the Claude Doc. Updated the repo tables here and the README's code layout for the new files |
| 2026-11-07 | Wrote local testing steps for Jian: Docker Compose, a Postman collection that gets Firebase tokens through the email/password REST sign-in (with a browser API key), DBeaver on `localhost:5432`, and teardown with `docker compose down -v` (the collection wasn't kept in the repo). Started #4/#5 (change a member's role) on branch `4-5-change-member-role`. Agreed the details: 200 with the updated member; same role → 200, nothing changes, not audited; a missing, null, unknown or lowercase role → 400; audit details `userId=…, from=…, to=…`. Updated issue #4. Wrote `ChangeMemberRoleTest` (22 tests, 27 runs), confirmed all 27 fail with the tests switched on (the route didn't exist), and committed them switched off. Chose "Member not found" for a missing target. Built #5: `MemberService.changeRole`, `ChangeRoleRequest` and `PATCH /api/checklists/{id}/members/{userId}`; the member-to-response mapping is now shared with the list. 73 of 73 tests pass. Opened PR #23. Ran `/review-pr` three times (a full review, a short re-review of the fix, then a full re-review), 6 risks in total: 4 fixed, 2 backlogged into #24. Fixed: a role change saved the whole member row and could undo a leave or star change made at the same moment (`eec486f`: targeted `ChecklistMemberRepository.updateRole`); a list deleted mid-change gave a 500 (`9c3dbde`: 404); the "changed since read" paths had no tests (`c0e4664`: tests that overlap a role change with a transfer (409) or a leave (404), using a row lock and waiting on `pg_stat_activity` so the timing is exact); a number in the body was read as a role, so `{"role": 1}` meant EDITOR (`1162cfc`: enums by name only, app-wide). Backlogged as [#24](https://github.com/munl/MyCheckList/issues/24), with a note on #12/#13: a role change racing a transfer can leave a list with no owner, and a write racing an archive can land on an archived list; both need a checklist-row lock. New decisions: "Writing one member column" and "Enums in request bodies". 80 of 80 tests pass. Merged PR #23 (on 2026-11-07) and synced the Claude Doc. Push to `main` was refused (branch protection), so the PROGRESS fix went through PR #25. Checked what each error returns: 400/403/404/409 all have a clear `detail`; an unreadable field value only gets "Failed to read request", and 401 has no body (fine, the status is enough). Created backlog [#26](https://github.com/munl/MyCheckList/issues/26): name the field (`"<field> has an invalid value"`, never the value sent) |
| 2026-10-30 | Started #6/#7 (list members) on branch `6-7-list-members`; kept the planned order (#6/#7 before #4/#5). Agreed the details: the owner first, then by join date, ties by `userId`; editors and viewers get no `email` key at all; `photoUrl` included; a missing name or photo is `null`; a super admin reading it isn't audited. Wrote 14 tests in `ListMembersTest` (switched off with `@Disabled("Waiting on #7")`), checked that all 14 fail when switched on, and made the 404 tests check "Checklist not found" so a missing route can't pass them. Added an optional `picture` to the `signedIn` test helper. Moved `MemberService` and the member tests to a new `member/` package; the member entity, repository and `MemberRole` stay in `checklist/`. Decided that super admins are separate overseer accounts for a future web dashboard and are never on lists, and created #20/#21 for it. Updated issue #6 with the agreed rules. Built #7: `MemberService.list` and `MemberController` (`GET /api/checklists/{id}/members`), loading members and their users in two queries. One run failed to connect to the test database (an SSL error from the Postgres container, not the code); two full reruns passed. Opened PR #22 (CI passed). Ran `/review-pr` three times (a full review, a short re-review of the fix, then a full re-review), 2 risks in total, both fixed: a rejoin kept the first join date (`b3602ce`: `ChecklistMemberRepository.restoreRemoved` resets `joined_at` in one targeted update; the column stays non-updatable on the entity; new "Join date on rejoin" decision), and that fix's `clearAutomatically` detached the caller's other entities, so changes after `addOrRestore` were lost (`a0dc569`: refresh only the member row). The final full re-review found no risks. 46 of 46 tests pass. Merged PR #22 (on 2026-10-31) |
| 2026-10-23 (later) | Confirmed the last open #10 rule: stars a removed member already earned today are kept. Updated issue #10. Merged #1 (shared test helpers in `support/`, PR #14). Built #2/#3 (removed members lose access) on one branch: `removed_at`, a one-owner index that ignores removed members, and every member query skipping them. Removed members also don't count in `memberCount` (new rule on #2). Added a test that the owned-lists limit ignores removed owner rows. Decided that a transfer to someone at the 200-list limit gets 409, and added that rule to #12/#13. Opened PR #16 for #2/#3 and ran `/review-pr` three times (a full review, a short re-review of the fixes, then a full re-review): 8 risks in total, 7 fixed and 1 backlogged as #17. The fixes added `MemberService.addOrRestore` (restores a removed member's row with their stars and streaks; leaves active members as they are; refuses OWNER; 409 on archived lists, 404 on missing ones) and an "Assigning" rule. Recorded the repeat-invite and reminder decisions. 29 of 29 tests pass. Merged PR #16; #3 had to be closed by hand because the PR said `Closes #2, #3`, so the workflow now says `Closes #12, closes #13` |
| 2026-10-23 | Designed and added the `/review-pr` skill with Jian (committed on `main` as an agreed exception). Agreed the workflow: never commit to `main`; one branch and PR per ticket pair; a separate reviewer agent reports every high risk plus medium ones up to 6, each with where, why, a failure scenario, a suggested fix and what else it affects; it skips what open tickets, recorded decisions or earlier PR threads already cover. Decisions are posted as one inline PR thread per risk, then each thread is answered and resolved. Backlog items become `backlog` issues on the board |
| 2026-10-22 | Planned the Members API test-first. Decided: soft removal (`removed_at`) with clean-up, transfer to any member with the old owner becoming an editor, the owner must transfer before leaving, the members list shows stars to everyone and emails to the owner only, and only leaving works on archived lists. Created GitHub issues #1–#13 as test/build pairs, with labels and the "V1 API" milestone |
| 2026-10-21 | Worked through the open questions. Invites: inbox only in V1, Resend email as a later nice-to-have, plus email privacy rules. Confirmed that all custom queries use bound parameters and recorded a "no string-built SQL" rule. Ran `./gradlew test` after the reorganization and storage controls: 16 of 16 pass. Star tiers stay global; the client app will suggest reward costs by size. Push notifications through FCM: the streak-at-risk reminder is in V1 (3 hours before the list's deadline, quiet hours in each person's own zone); invite, reward-request, approval and team-finished notifications are recorded for later |
| 2026-10-15 (evening) | Reviewed storage growth (it's linear, about 2 MB per year for a 10-item daily list). Agreed on three ways to keep it down: lazy occurrences, compacting history after 90 days, and auto-pausing lists after 14 days without activity. Schema: `checklists.last_activity_at`, `checklist_schedules.paused_at`, and `item_count`, `completed_item_count` and `compacted_at` on occurrences. Config: `app.history.full-detail-days=90`, `app.schedule.auto-pause-after-days=14`. V1 was edited in place again, since there's still no persistent database |
| 2026-10-15 (later) | Confirmed the new schema: 16 of 16 tests pass. Reorganized the code by feature, with `api/`, `domain/` and `data/` subfolders and one entity per file (25 files became 57; no logic changed). Moved the Testcontainers setup to `src/test/.../support/` |
| 2026-10-15 | Designed repeating lists, stars, streaks, a team bonus and rewards with Jian. Every list became a template plus per-period occurrences, with a schedule table following RFC 5545. Added a star ledger, cached balances and streaks, rewards and redemptions (stars held, owners or editors approve, no self-approval). Rewrote V1 in place, since no real database exists yet. Checked every new constraint against Postgres 16. Updated the entities and tests (16 total, not yet run). Removed `completion_mode` (it may come back as `EACH` in a later migration). The checklist response now has `timeZone` and no longer has `completedItemCount` |
| 2026-10-14 (later) | Decided on a modular monolith and reviewed security. Added the authorization layer, problem-detail errors, `@CurrentUser` and the checklists API; 14 of 14 tests pass. Set the Firebase project ID. Wrote `scripts/create-github-issues.sh` |
| 2026-10-14 | Planned the schema and roles, and added the super admin role. Scaffolded the Spring Boot project. Installed Docker; `./gradlew test` passes 3 of 3. Pushed to `munl/MyCheckList` on `main`. Added this progress file |
