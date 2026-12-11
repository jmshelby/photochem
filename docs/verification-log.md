# Verification log

Bugs found while testing the system end to end (symptom → cause → fix).

| # | Area | Symptom | Cause | Fix |
|---|------|---------|-------|-----|
| 1 | Photos | Limiting photos per listing could leave a home with no front-exterior photo, so the results reveal showed an interior instead | `select-photos` preferred interior-tagged photos and could drop all exteriors | Always keep one front-exterior photo (or the first photo) when trimming |
| 2 | Admin/CLI | `admin purge` and `classify --help` crashed with a compile error | Used `#'ns-name` var-quote on a namespace for the docstring | Use `(meta (find-ns ...))` |
| 3 | UI/API | Blank page: the app script never ran | Pedestal's default Content-Security-Policy (`strict-dynamic`) blocks same-origin `<script src>` | Explicit CSP allowing `'self'` scripts plus OSM map tiles; no HSTS on local http |
