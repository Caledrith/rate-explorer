-- CSV rate files, and the indexes that keep provider-first searches fast as files grow.

-- A CSV file is read through a column mapping chosen when it is uploaded; the mapping is
-- kept with the file so a rate can be traced back to the column each value came from.
alter table source_file
    add column format text not null default 'json' check (format in ('json', 'csv')),
    add column column_mapping jsonb;

-- Where a CSV price was written: its first row (the header is row 1) and how many
-- consecutive rows, differing only in NPI, were folded into it. Null for JSON files.
-- Neither is indexed: they are only read after a price has been found by its id.
alter table price_record
    add column source_row bigint,
    add column source_row_count int;

-- A search narrowed to an NPI or a tax ID can start from the provider and go straight to
-- its prices for the code, instead of reading every price for the code and filtering.
-- It also serves "how many codes does this provider have", which had no index to use.
create index price_record_provider_idx on price_record (source_file_id, provider_ref_id, search_code);

-- NPI lookups are always within one file. The old index was on npi alone, so a lookup read
-- that NPI's rows from every loaded file. The file id is copied onto the row (it always
-- equals the provider group's) so the index can lead with it.
alter table provider_group_npi add column source_file_id bigint;

update provider_group_npi n
set source_file_id = pg.source_file_id
from provider_group pg
where pg.id = n.provider_group_id;

alter table provider_group_npi alter column source_file_id set not null;

drop index provider_group_npi_npi_idx;
create index provider_group_npi_file_npi_idx on provider_group_npi (source_file_id, npi, provider_group_id);

-- The mapping confirmed for a set of CSV headers, offered as the default the next time a
-- file with the same headers arrives. The signature is the cleaned headers, sorted.
create table saved_column_mapping (
    header_signature text primary key,
    mapping          jsonb       not null,
    updated_at       timestamptz not null default now()
);
