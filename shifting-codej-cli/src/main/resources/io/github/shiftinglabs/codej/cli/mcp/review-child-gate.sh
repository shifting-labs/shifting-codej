#!/bin/sh
# Review child gate, run by Claude Code as a PreToolUse hook.
#
# The task's MCP token cannot tell the root agent from a child it starts, and a
# child inherits every MCP tool. Claude Code marks a child's tool call with
# agent_id in the hook input. This gate keeps every host tool that saves or
# changes state with the root agent, and admits only read-only Explore children.
# A call whose JSON cannot be read is refused.

# Prints one string field of the hook input: plutil parses the JSON on macOS, jq on Linux.
field() {
  if [ -x /usr/bin/plutil ]; then /usr/bin/plutil -extract "$1" raw -o - - 2>/dev/null
  else /usr/bin/jq -ser "select(length == 1) | .[0].$1 | strings" 2>/dev/null
  fi
}

payload=$(cat)
name=$(printf '%s' "$payload" | field tool_name) || {
  echo "This tool call could not be read, so it was refused." >&2
  exit 2
}
case "$name" in
  Agent|Task)
    [ "@REVIEW_ONLY@" = "false" ] && exit 0
    kind=$(printf '%s' "$payload" | field tool_input.subagent_type)
    [ "$kind" = "Explore" ] && exit 0
    echo "A review may start only read-only Explore subagents, for searching and exploring." >&2
    exit 2
    ;;
esac
printf '%s' "$payload" | field agent_id >/dev/null || exit 0
case "$name" in
  @CHILD_TOOLS@) exit 0 ;;
esac
echo "This tool belongs to the main agent. Report your result to it instead." >&2
exit 2
