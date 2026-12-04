-- Rate files can also arrive as an upload from the browser, not only through the index.
--
-- An uploaded file has no index and no reporting structure, so those columns become
-- optional. Its file_url is "upload:" followed by the SHA-256 of the bytes received, which
-- keeps file_url unique and makes sending the same file twice a no-op.
alter table source_file
    add column origin text not null default 'index' check (origin in ('index', 'upload')),
    alter column index_url drop not null,
    alter column reporting_structure_index drop not null;
