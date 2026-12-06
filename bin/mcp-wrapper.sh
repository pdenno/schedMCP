#!/bin/bash
# Start schedMCP as a STDIO MCP server (for Claude Desktop).
# The :stdio alias forces the STDIO transport and puts env/tools (dev_eval, sched-mcp.stdio-main) on the classpath.
# stdio-main also starts nREPL on port 7888 so you can cider-connect to the running system.
# DBs are in $SCHED_MCP_DB if set (e.g. in the claude_desktop_config.json "env"), otherwise ./dbs.
LOG_FILE="/home/pdenno/Documents/git/schedMCP/logs/wrapper.log"

echo "$(date): Starting schedMCP with PID $$" >> "$LOG_FILE"

cd /home/pdenno/Documents/git/schedMCP
exec clojure -M:stdio -m sched-mcp.stdio-main 2>> "$LOG_FILE"
