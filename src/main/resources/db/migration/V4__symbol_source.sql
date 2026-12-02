-- Where each definition of a version's sources jar is (SourceLocations.scala), for the
-- get_symbol_source tool, so a version is parsed once. Every row can be rebuilt from
-- Maven Central, so rows can be deleted at any time; a daily prune drops versions not
-- read in 30 days.

-- One row per located version. `parser_version`: rows from an older locator are
-- computed again. `definitions` = 0 records that the sources hold no Java, Scala or Kotlin.
create table symbol_sources (
  group_id       text        not null,
  artifact_id    text        not null,
  version        text        not null,
  parser_version int         not null,
  definitions    int         not null,
  parsed_at      timestamptz not null default now(),
  accessed_at    timestamptz not null default now(),
  primary key (group_id, artifact_id, version)
);

-- One row per definition (types and members, private ones too). An fqn can repeat:
-- overloads, a Scala class and its companion, Kotlin expect/actual. Lines are 1-based:
-- `start_line` is the doc comment's (or first annotation's), `name_line` the signature's.
create table symbol_source (
  group_id    text not null,
  artifact_id text not null,
  version     text not null,
  fqn         text not null,
  path        text not null,
  start_line  int  not null,
  name_line   int  not null,
  end_line    int  not null,
  foreign key (group_id, artifact_id, version) references symbol_sources on delete cascade
);

-- Lookups are by version and fqn, any case; the version prefix also serves the
-- per-version scans (suggestions, a file's definitions) and the cascade.
create index symbol_source_fqn_idx on symbol_source (group_id, artifact_id, version, lower(fqn));
create index symbol_sources_accessed_idx on symbol_sources (accessed_at);
