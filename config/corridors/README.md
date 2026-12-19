# Corridor and sanctions rules (overrides)

The payments service reads its rails, cross-border corridors, sanctions regimes, processors and listed parties from
`rust/compute-mcp/rules/corridors.json` (built in), then merges every `*.json` file in this folder over it, top-level
key by key. `countries` is merged country by country; every other key (for example `listed_parties` or `regimes`)
is replaced whole. Restart the `payments` service to pick up a change: `docker compose restart payments`.

Keep this folder owned by compliance. Typical uses:

- `listed-parties.json`: your daily export of the OFAC SDN, EU, UK OFSI and UN lists, as
  `{"listed_parties": [{"name": "...", "aliases": [], "bic_prefix": "XXXXRUMM", "country": "RU", "regimes": ["US","EU"]}]}`.
  The built-in list is a small illustrative sample, not a screening list.
- `regimes.json`: a change to a programme (a new package, a general license, a lifted measure), with `as_of` updated.
- `countries.json`: a country the built-in data does not have, or a change to one (for example a bank cut from SWIFT).

Every answer carries `rules_as_of` and a disclaimer: the engine is a first line, not legal advice, and anything marked
needs_review or needs_license waits for a named person in compliance.
