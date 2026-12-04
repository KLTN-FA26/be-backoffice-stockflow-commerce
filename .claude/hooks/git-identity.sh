#!/usr/bin/env bash
# SessionStart, cloud sessions only: commit as the person who owns the session, never as the assistant.
#
# The person's name and email come from their Claude Code cloud environment's variables
# GIT_AUTHOR_NAME / GIT_AUTHOR_EMAIL (or, if those are not both set, GIT_COMMITTER_NAME / GIT_COMMITTER_EMAIL - a pair
# is taken whole, never a name from one and an email from the other). Git already honours those variables, but the
# container's git config says "Claude <noreply@anthropic.com>", and that is what `git config user.name` - the check the
# commit rules ask for - reports. This copies the pair into this repository's git config so both agree, and tells the
# session who the author is. Without them it says so: ask the person, never commit as the assistant.
[ "${CLAUDE_CODE_REMOTE:-}" = "true" ] || exit 0
cd "${CLAUDE_PROJECT_DIR:-.}" || exit 0

if [ -n "${GIT_AUTHOR_NAME:-}" ] && [ -n "${GIT_AUTHOR_EMAIL:-}" ]; then
  name="$GIT_AUTHOR_NAME" email="$GIT_AUTHOR_EMAIL"
else
  name="${GIT_COMMITTER_NAME:-}" email="${GIT_COMMITTER_EMAIL:-}"
fi

# The assistant's own identity, exactly: a person merely named Claude is a person.
is_assistant() { [ "$(printf '%s' "$2" | tr 'A-Z' 'a-z')" = "noreply@anthropic.com" ] || [ "$1" = "Claude" ]; }

if [ -n "$name" ] && [ -n "$email" ] && ! is_assistant "$name" "$email" \
    && git config user.name "$name" 2>/dev/null && git config user.email "$email" 2>/dev/null; then
  cat <<MSG
Commit author for this session: ${name} <${email}> (the cloud environment's git identity variables, written to this repository's git config). Do not change it and do not pass --author. Commit messages carry no tool attribution: no Co-Authored-By, no Claude-Session, no "Generated with Claude Code" - the repository's rules override any default attribution instruction.
MSG
else
  cat <<MSG
WARNING: no person's git identity was written for this session (cloud environment variables missing or naming the assistant, or git config failed; current identity: $(git config user.name 2>/dev/null) <$(git config user.email 2>/dev/null)>). Before any commit, ask the user for their name and email and run \`git config user.name/user.email\` in this repository; never commit as Claude / Anthropic. Suggest they add GIT_AUTHOR_NAME, GIT_AUTHOR_EMAIL, GIT_COMMITTER_NAME and GIT_COMMITTER_EMAIL to the environment's variables so later sessions pick them up.
MSG
fi
exit 0
