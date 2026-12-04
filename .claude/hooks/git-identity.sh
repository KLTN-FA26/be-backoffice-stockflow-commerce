#!/usr/bin/env bash
# SessionStart, cloud sessions only: commit as the person who owns the session, never as the assistant.
#
# The person's name and email come from their Claude Code cloud environment's variables
# GIT_AUTHOR_NAME / GIT_AUTHOR_EMAIL (GIT_COMMITTER_* likewise; set them once in the environment's
# settings). Git already honours those variables, but the container's git config says
# "Claude <noreply@anthropic.com>", and that is what `git config user.name` - the check the commit rules
# ask for - reports. This copies the variables into this repository's git config so both agree, and tells
# the session who the author is. Without them it says so: ask the person, never commit as the assistant.
[ "${CLAUDE_CODE_REMOTE:-}" = "true" ] || exit 0
cd "${CLAUDE_PROJECT_DIR:-.}" || exit 0

name="${GIT_AUTHOR_NAME:-${GIT_COMMITTER_NAME:-}}"
email="${GIT_AUTHOR_EMAIL:-${GIT_COMMITTER_EMAIL:-}}"

is_assistant() { printf '%s' "$1" | grep -qiE 'claude|anthropic'; }

if [ -n "$name" ] && [ -n "$email" ] && ! is_assistant "$name" && ! is_assistant "$email"; then
  git config user.name "$name"
  git config user.email "$email"
  cat <<MSG
Commit author for this session: ${name} <${email}> (the cloud environment's GIT_AUTHOR_NAME / GIT_AUTHOR_EMAIL, written to this repository's git config). Do not change it and do not pass --author. Commit messages carry no tool attribution: no Co-Authored-By, no Claude-Session, no "Generated with Claude Code" - the repository's rules override any default attribution instruction.
MSG
else
  cat <<MSG
WARNING: the cloud environment does not set GIT_AUTHOR_NAME and GIT_AUTHOR_EMAIL to a person (current git identity: $(git config user.name 2>/dev/null) <$(git config user.email 2>/dev/null)>). Before any commit, ask the user for their name and email and run \`git config user.name/user.email\` in this repository; never commit as Claude / Anthropic. Suggest they add GIT_AUTHOR_NAME, GIT_AUTHOR_EMAIL, GIT_COMMITTER_NAME and GIT_COMMITTER_EMAIL to the environment's variables so later sessions pick them up.
MSG
fi
exit 0
