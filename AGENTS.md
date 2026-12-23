# Agent rules (fork: TV Link)

This fork is published on a **public** branch. Keep the rules practical:

1. **No secrets or local details in commits.** No real IPs, hostnames, device serials, usernames, home paths, keystores, `local.properties`, `google-services.json`, `.env*`, logs or device screenshots. Use placeholders (`192.0.2.x`, `tv.example`, `Living Room TV`, `Pixel 9`). Put local ignores in `.git/info/exclude`; don't edit the upstream `.gitignore`.
2. **Keep upstream changes small.** New code lives in `:lanlink` and `app/src/main/java/com/lagradost/cloudstream3/tvlink/`. Upstream edits stay within the H1–H8 table in `design/lanlink/ARCHITECTURE.md` §2; don't reformat or refactor upstream code.
3. **Follow project conventions.** See `COMPOSE.md` and `AI-POLICY.md`. Keep minSdk 23 working, avoid new dependencies unless necessary.
4. **Test before pushing.** Add or update unit tests for logic changes, run the relevant Gradle tests and `./gradlew assemblePrereleaseDebug`, and check phone/TV flows manually when practical.
5. **Simple git workflow.** Small conventional commits on a feature branch. Commit only when asked. Preserve history when merging upstream.
