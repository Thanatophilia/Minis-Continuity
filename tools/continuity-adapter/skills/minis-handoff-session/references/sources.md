# Sources and adaptation scope

These three `minis-*` skills are independent Python/Markdown implementations, not forks that run the DSH plugin code. No upstream JavaScript, ACP kernel, packages or installer are bundled or executed.

- Step-boundary handoff idea: cry-flu/dsh-session-rotate, https://github.com/cry-flu/dsh-session-rotate (MIT; npm's same-named jiuge package is a different project).
- Structured session handoff idea: BlueOcean3214/dsh-handoff-session, https://github.com/BlueOcean3214/dsh-handoff-session (MIT).
- Checkpoint/search/restore idea: ranxianglei/billion-context, https://github.com/ranxianglei/billion-context (MIT).

The originals require DSH/Cordis or a real model API proxy. Minis skills do not supply these hooks. Installed capability: cooperative observable-tool-round counting (90), local reviewed checkpoints, history search/restore, explicit one-shot scheduled continuation in a new chat. Not installed: native step callbacks, request rewriting, automatic removal of live context, cached-prefix optimization, UI switching, polling services, cloud summaries or provider changes.

State and history snapshots stay in `/var/minis/shared/minis-continuity/`, mode 0700 directories / 0600 files where supported. Best-effort redaction is not a guarantee that snapshots contain no sensitive information. Original chat history remains untouched.
