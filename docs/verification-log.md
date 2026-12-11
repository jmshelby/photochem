# Verification log

Bugs found while testing the system end to end (symptom → cause → fix).

| # | Area | Symptom | Cause | Fix |
|---|------|---------|-------|-----|
| 1 | Photos | Limiting photos per listing could leave a home with no front-exterior photo, so the results reveal showed an interior instead | `select-photos` preferred interior-tagged photos and could drop all exteriors | Always keep one front-exterior photo (or the first photo) when trimming |
| 2 | Admin/CLI | `admin purge` and `classify --help` crashed with a compile error | Used `#'ns-name` var-quote on a namespace for the docstring | Use `(meta (find-ns ...))` |
| 3 | UI/API | Blank page: the app script never ran | Pedestal's default Content-Security-Policy (`strict-dynamic`) blocks same-origin `<script src>` | Explicit CSP allowing `'self'` scripts plus OSM map tiles; no HSTS on local http |
| 4 | Docker | UI image stage failed: `UnsupportedClassVersionError` | shadow-cljs 3 requires Java 21; Debian bookworm only ships OpenJDK 17 | Copy the Temurin 21 JDK into the Node build stage |
| 5 | Merge | Neighboring homes and builder floor plans were merged into one property (up to 6 Redfin listings in one home) | The geo fallback matched any single nearby property without a unit number, including other listings from the same source | A match now needs a different source, the same house number and unit, and no conflicting MLS number. Redfin floor-plan listings without a street address are skipped |
| 6 | Merge | After the bug 5 fix, a Redfin listing for the same home (different address spelling) was not merged | `unit-of` parsed the `\|zip` suffix of the normalized address as a unit number, so units never matched | Parse units from the street-line part only; covered by the `cross-source-merge` integration test |
| 7 | Docker | `docker compose run --rm crawler --location …` printed the role list instead of crawling | Run args replace the service `command`, which held the role name | The tool services (`crawler`, `admin`, `classify`) put the role in their entrypoint |
