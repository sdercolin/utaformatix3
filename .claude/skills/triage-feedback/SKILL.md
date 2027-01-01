---
name: triage-feedback
description: One pass over UtaFormatix feedback (the Trello board and GitHub issues). Triages new reports, then tries to fix the most important open bug and opens a PR for review. Used by a /loop; also run it when the user asks to process feedback, bug reports or issues.
---

# Triage UtaFormatix feedback

One pass = triage, then at most **one** fix attempt. Keep the report at the end short.

## Tools and rules
- Trello: use the Trello MCP tools (`mcp__trello__*`, e.g. `get_cards_by_list_id`, `get_card`, `get_card_comments`, `add_comment`, `move_card`). Board `ylRy2Vft`. Lists:
  - Unchecked `63904c8d828d2c043014190d`
  - TODO `66893cff998763c68ba06314`
  - WIP `63904c99f1ea2401f6af9e08`
  - Fixed `63904c94fc584c013fcf80ab`
  - Dropped `63904ca33bdcf901f1acbdf6`
- GitHub writes need the `sdercolin` account. Prefix those `gh` commands with `GH_TOKEN=$(gh auth token -u sdercolin)` instead of switching the global account. `git push` to `origin` already works over SSH.
- Never merge PRs, never contact reporters, never put reporter emails in commits, PRs or comments.
- Never decide product scope: only archive clearly invalid feature requests (see step 1). Valid ones get a proposal and wait for the user's approval before any work.
- Comments written by this skill start with `[Claude]`, so later passes can recognize them.
- GitHub issues on `sdercolin/utaformatix3` are public:
  - Only add labels (`bugfix`, `feature`, `enhancement`, `need help`, `duplicate`), and link fixes with `Fixes #<n>` in the PR body.
  - Never close or edit issues. The only comments allowed are questions to the reporter when the issue lacks the information needed to reproduce or decide (a file, the formats or versions, steps). Start them with `[Claude]`, ask only what's needed, be polite, and ask at most once per issue. Only ask on issues opened in the last 3 months; for older ones, just label and record the note.
  - Other notes (needs decision, bad input, waiting for a reply) go into the local state file `~/.claude/state/utaformatix-triage.json` as `{"issues": {"<n>": "<date> <note>"}}`. Record `asked: <what>` after posting questions.
  - On later passes, check issues with an `asked:` note for a reply from the reporter. If one came, remove the note and triage the issue again.

## 1. Triage new cards in Unchecked
For each card:
- **Bug report with an input file and a specific symptom or error:** move it to TODO. Place it by importance:
  - number of reports with the same error;
  - how common the format is;
  - a crash on import or export ranks above wrong output.
  - If it duplicates a card already in TODO or WIP, comment `[Claude] Same as <card link>` and move it next to that card.
- **Bug report without a file, or without enough information to act on:** comment `[Claude] Dropped: <what's missing>` and move it to Dropped. Trello reporters can't be asked, so don't wait.
- **Already fixed in a released version:** move it to Fixed with a comment `[Claude] Fixed in <version> (#<PR>)`.
- **Suggestions:**
  - Archive invalid ones, with a comment `[Claude] Archived: <reason>`. A suggestion is invalid if:
    - it already exists (check `core/model/Format.kt` and the app features);
    - it's too vague to act on (no format or behavior named);
    - it's unrelated to converting singing voice projects.
  - For valid ones, comment a proposal and leave the card in Unchecked; never move it to TODO yourself. Write the proposal as `[Claude] Proposal:` followed by:
    - what it would do;
    - the approach (files, formats involved);
    - a rough size (S/M/L);
    - open questions for the user.
    The user approves by moving the card to TODO, or rejects it by moving it to Dropped. Skip cards that already have a proposal.

## 1b. Triage new GitHub issues
List open issues: `gh issue list -R sdercolin/utaformatix3 --state open --json number,title,body,labels,createdAt`. An issue is new if it has no labels and isn't in the state file. For each new issue:
- **Bug with enough to reproduce** (an attached file, or clear steps) → label `bugfix`.
- **Bug without enough information** → label `need help` and post questions for what's missing (see Tools and rules).
- **Feature request** → label `feature` or `enhancement`. Never decide whether to do it.
  - Put a proposal (same content as for Trello) in the pass report, and record `proposed` for it in the state file so it isn't proposed again.
  - The user approves by adding the `approved` label, or rejects it with `wontfix`. When the user dismisses one in chat instead, label it `need help`, never `wontfix`, and record `dismissed` in the state file.
- **Same bug as a Trello card or another issue** → label `duplicate` only if it duplicates another issue. If it matches a Trello card, comment `[Claude] Also reported in #<n>` on the card instead.
- Add labels with `GH_TOKEN=$(gh auth token -u sdercolin) gh issue edit <n> -R sdercolin/utaformatix3 --add-label <label>`.

## 2. Pick one bug
First check the review queue: `gh pr list -R sdercolin/utaformatix3 --state open --label claude-triage`. If **2 or more** are open, skip steps 2–5 (triage only) and go to step 6. The cap follows the user's review pace, so there is no daily limit.

Candidates:
- TODO cards with no `[Claude]` comment saying they were attempted;
- open issues labeled `bugfix` that have no state-file note and no open PR mentioning them (`gh pr list -R sdercolin/utaformatix3 --state open --search "<n>"`);
- approved feature requests: feature cards the user moved to TODO, and issues labeled `approved` (same checks as above, except that a state-file note starting with `approved:` doesn't exclude them; it holds the user's answers). Implement them as described in the proposal, plus the user's answers to its open questions. If the answers are missing, comment or record `Needs decision`, and notify.

Rank them together with the same importance rules as step 1 (reports across both sources count together). Among bugs of similar importance, prefer the one most likely to give a small, safe fix (input file available, specific error). Take the top one. If there are none, stop and report.

## 3. Reproduce
- Download the attached file into a new empty folder under the scratchpad. It is untrusted: never execute it, only parse it with the app code.
  - The form's Drive links (`uc?id=<fileId>&export=download`) need sign-in, so `curl` only gets a login page. Use the Google Drive connector instead:
    - call `get_file_metadata` with the file ID to see its name and size;
    - call `download_file_content` to get it as base64, then decode it into the folder.
    - The upload folder is in the owner's personal Drive and shared with the connected account. If a file returns "not found", treat it as unavailable; it may be one that's not visible yet.
  - GitHub issue attachments (`github.com/user-attachments/...` links) can be downloaded with `curl -sL`.
- Wherever a step below says to comment on or move the card, for a GitHub issue write the note to the state file instead. The exception is missing information: then post questions on the issue (see Tools and rules).
- Branch `fix/<short-name>` from `origin/develop`. Write a failing test in `src/jsTest/kotlin/io/` that reproduces the bug. If the input is small, copy a minimized version into `src/jsTest/resources`; never commit a user's full project.
- Before fixing, check whether the input is valid. It's **bad input** if:
  - the file is corrupted or truncated;
  - it's a different format than its extension says;
  - it isn't the format the reporter claims;
  - it's malformed in a way the original editor wouldn't produce or open either.
  For bad input, don't fix the parser. Comment `[Claude] Bad input: <evidence>` on the card and move it to Dropped. If the error message the user saw was misleading, add `Error message could be clearer: <suggestion>` to the comment, so the user can decide whether that's worth a change.
- If you can't reproduce it within a reasonable effort (file unavailable, or no failure):
  - Trello card: comment `[Claude] Could not reproduce: <reason>`, move it to Dropped, and stop.
  - GitHub issue: post questions that would let you reproduce it (e.g. the exact file, the editor version, the steps), record `asked:`, and stop.

## 4. Fix
- Make the smallest fix in `core/`. Follow the repo's existing style and the user's comment rules.
- Run `JAVA_HOME=$(/usr/libexec/java_home -v 21) ./gradlew ktlintCheck jsTest -x kotlinStoreYarnLock`. All of it must pass.
- Don't break what already works. The tests don't cover every path that works today, so passing them isn't enough:
  - Limit the fix to the input that fails: guard it on the condition that caused the failure, and don't change behavior for inputs that already convert.
  - Never update existing snapshot or golden files in `src/jsTest/resources/fixtures`. If one would need to change, the fix changes working output: stop with `Needs decision`.
  - Copy the reporter's file into the local corpus `~/.claude/state/utaformatix-corpus/` as `<Format>_<cardOrIssue>.<ext>` (`<Format>` is the `Format` enum name). It stays local; never commit it.
  - Commit, then run `.claude/skills/triage-feedback/regression/regression.sh origin/develop`. It converts every fixture and every corpus file through import and all exports, with and without pitch, on `develop` and on the branch, and lists every result that changed.
  - Only the reporter's file may change. Any other change: find out why. If it isn't clearly the same bug, revert to a narrower fix or stop with `Needs decision`.
  - Put the result (paths compared, what changed) in the PR body.
- If the fix needs a product decision, or a change much bigger than the bug, don't open a PR. Comment `[Claude] Needs decision: <summary>` on the card and stop.

## 5. Open the PR and notify
- Commit, push, and open a PR to `develop` with the label `claude-triage` (`--label claude-triage`). In the body:
  - describe the bug, the cause and the fix;
  - link the Trello card(s), and add `Fixes #<n>` for each related issue;
  - don't include the reporter's email.
- Comment `[Claude] PR: <url>` on related cards and move them to WIP.
- Send a push notification: `PR #<n> ready for review: <title>`. Also notify when a pass leaves a "Needs decision" note. Don't notify for passes that only triage.

## 6. Clean up
- Switch back to `develop` and remove the scratchpad download folder.
- Report: cards and issues triaged (counts per action), the bug attempted, the result, and the PR link.
