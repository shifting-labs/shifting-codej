#!/bin/sh
# Codex supplies agent_id to PreToolUse for child calls. Its task MCP token does not.
# Children read and communicate; every tool that changes something stays with the root.

# Prints one string field of the hook input: plutil parses the JSON on macOS, jq on Linux.
field() {
  if [ -x /usr/bin/plutil ]; then /usr/bin/plutil -extract "$1" raw -o - - 2>/dev/null
  else /usr/bin/jq -ser "select(length == 1) | .[0].$1 | strings" 2>/dev/null
  fi
}

payload=$(/bin/cat)
name=$(printf '%s' "$payload" | field tool_name) || {
  echo "This tool call could not be read, so it was refused." >&2
  exit 2
}
printf '%s' "$payload" | field agent_id >/dev/null || exit 0
case "$name" in
  @CHILD_TOOLS@) exit 0 ;;
  Bash|write_stdin) exit 0 ;;
  collaborationsend_message|send_message)
    target=$(printf '%s' "$payload" | field tool_input.target)
    root=$(printf '%s' "$payload" | field session_id)
    [ "$target" = "/root" ] && exit 0
    [ -n "$root" ] && [ "$target" = "$root" ] && exit 0
    ;;
esac
echo "Subagent scope: use the tools listed for subagents, sandboxed source searches, or messages to the main agent. Leave changes and permission requests to the main agent. Return missing evidence in your final answer; do not retry denied calls." >&2
exit 2
