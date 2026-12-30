# Changelog

## Unreleased

### Breaking Changes

- `explain-plan` now uses `mode` alone to control execution. Dynamic mode runs only SQL starting with `SELECT` and rejects legacy `execute=false` requests. Remove `execute` and use the default static mode for estimates without execution.

### Security

- Removed the dynamic plan execution path that could commit DDL despite a subsequent rollback. Pass `xplanOptions` to `DBMS_XPLAN` as a bind parameter.
