# Taste

## Workflow & environment

- Development environment has no CI access and no installable/runnable toolchains (maven, git, node, java, python, perl). Prefer plans and changes that are pure file edits — don't propose steps whose verification depends on running builds, package managers, or version control. Confidence: 0.85
- Prefers PostgreSQL over Oracle for the application's own/local database; dropping Oracle as the app DB is fine. But Oracle stays required for the external production `pp_log` read path — treat that as a separate context and don't remove it. Confidence: 0.8

## Configuration & secrets

- Deployed-app secrets and environment variables come from a server-side `.onsemi-shared.env` file loaded as a systemd `EnvironmentFile` on the deployment host (same pattern as EXNR). Never commit secrets to the repo and never bake them into `application-*.yml` — config should reference environment variables only. Confidence: 0.9
