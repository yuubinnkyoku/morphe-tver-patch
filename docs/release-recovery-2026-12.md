# Release pipeline incident, 2026-12-11

The v1.2.0-dev.35 Release run (#176) pushed the changelog commit and the
`v1.2.0-dev.35` tag, then failed because GitHub rejected the push of the
`refs/notes/semantic-release-v1.2.0-dev.35` ref (generic `(failed)`, no
ruleset violation). No GitHub Release or `.mpp` asset was created.

Because gradle-semantic-release-plugin infers the previous version from
git notes, the missing dev.35 note made the next run compute dev.35 again
and abort on the existing tag (`fatal: tag 'v1.2.0-dev.35' already exists`).

Recovery: delete the remote tag, then push this commit to retrigger the
Release workflow. The plugin re-creates v1.2.0-dev.35 with both fixes
(dacfb82 lifecycle-state hold, fb29149 single reflection per decision).
