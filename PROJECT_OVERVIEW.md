# schedTBD Project Overview

## Project Purpose

schedTBD is a Model Context Protocol (MCP) implementation of schedulingTBD's Discovery Schema system for manufacturing scheduling. It uses human/machine teaming through conversational interviews to build customized scheduling systems.

## Key Concepts

### Discovery Schema (DS)
- **Definition**: Template data structures with instructions that guide interviewers to collect domain-specific scheduling information
- **Purpose**: Encode manufacturing scheduling expertise in a form that LLMs can use to conduct intelligent interviews
- **Note**: Previously called "EADS" (Example Annotated Data Structure) - this term is now deprecated

### Core Components
1. **Orchestrator** - Selects which Discovery Schema to pursue next based on conversation progress
2. **Interviewer** - Conducts interviews using Discovery Schemas to gather information
3. **Schema-Conforming Response (SCR)** - Structured data extracted from each user answer
4. **Aggregated SCR (ASCR)** - Combined knowledge from all SCRs for a given Discovery Schema

## Checking Running Status
1. Evaluate `env/dev/develop/repl.clj` so that we can both use the same namespace aliases.
2. Execute `(develop.repl/ns-setup!)` for the same reason.
3. Check that `@mcore/mcp-server-atm` is non-nil. If not, run `(user/start)`.

### Known Issues (if MCP tools aren't available):
- The MCP server runs in the REPL but Claude Desktop might not be connected to it.
- Check if the `sur_start_expert` tool is available.

## Project Structure

### Living Documents (in `/docs/`)
These documents evolve as the project develops:
- `development-plan.md` - Current architecture and implementation plans
- `current-state.md` - Description of what is currently implemented
- `development-guidelines.md` - Coding standards and practices
- Other design documents as needed

## For AI Assistants



## Getting Started

1. Review the current state in `/docs/current-state.md` and plans in `/docs/development-plan.md`
2. Check known issues and bugs in those documents
3. Look at Discovery Schema examples in `examples/schedulingTBD/`
4. Follow patterns in `src/sched_tbd/tools/` (adapted from `examples/sched6/`) for MCP tool implementation

This project is actively evolving. Always check the living documents in `/docs/` for the most current information.
