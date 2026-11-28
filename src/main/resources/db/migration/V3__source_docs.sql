-- API docs read from sources jars (SourceDocs.scala) for versions that publish no
-- javadoc jar or an empty one, so each version is parsed once. Every row can be
-- rebuilt from Maven Central, so rows can be deleted at any time; a daily prune
-- drops versions not read in 30 days.

-- One row per parsed version. `parser_version`: rows from an older parser are
-- parsed again. `declarations` = 0 records that the sources hold no Java or Scala.
create table source_docs (
  group_id       text        not null,
  artifact_id    text        not null,
  version        text        not null,
  parser_version int         not null,
  declarations   int         not null,
  parsed_at      timestamptz not null default now(),
  accessed_at    timestamptz not null default now(),
  primary key (group_id, artifact_id, version)
);

-- One row per documented type (or top-level definition). `id` is the fqn, with a
-- `$` suffix for a Scala object (it can share its companion class's fqn).
-- `members` is a JSON array of SourceDocs.Member.
create table source_doc (
  group_id    text  not null,
  artifact_id text  not null,
  version     text  not null,
  id          text  not null,
  fqn         text  not null,
  kind        text  not null,
  signature   text  not null,
  path        text  not null,
  line        int   not null,
  doc         text,
  members     jsonb not null,
  primary key (group_id, artifact_id, version, id),
  foreign key (group_id, artifact_id, version) references source_docs on delete cascade
);

create index source_docs_accessed_idx on source_docs (accessed_at);
