import { useQueryClient } from '@tanstack/react-query'
import { useId, useRef, useState } from 'react'
import { ApiError, isCsvName, previewCsv, uploadFile } from '../../api/client.ts'
import { useRemoveUpload } from '../../api/queries.ts'
import type { CsvPreview, FilesResponse, SourceFile } from '../../api/types.ts'
import { Button, Mono, Select } from '../../components/ui.tsx'
import { formatMegabytes } from '../../lib/format.ts'
import { ColumnMapper } from './ColumnMapper.tsx'

/** An upload in flight. Once every byte is sent, the server is still reading the file in. */
interface Sending {
  name: string
  sent: number
  total: number
}

/**
 * Which rate file is being read, and the way to add another. It appears only where there is
 * a choice to make: on a server that takes uploads, or one that already holds some.
 */
export function FileBar({
  files,
  defaultFile,
  selectedId,
  onSelect,
}: {
  files: FilesResponse | undefined
  /** The file the index points to, once it has loaded. */
  defaultFile: SourceFile | null
  /** The uploaded file being read, or null for the default. */
  selectedId: number | null
  onSelect: (id: number | null) => void
}) {
  const queryClient = useQueryClient()
  const remove = useRemoveUpload()
  const picker = useRef<HTMLInputElement>(null)
  const selectId = useId()
  const [sending, setSending] = useState<Sending | null>(null)
  const [problem, setProblem] = useState<string | null>(null)
  // A CSV file waits here, with the start of it read, until its columns are confirmed.
  const [mapping, setMapping] = useState<{ file: File; preview: CsvPreview } | null>(null)

  if (!files || (!files.uploadsEnabled && files.uploads.length === 0)) return null
  const selected = files.uploads.find((file) => file.id === selectedId) ?? null

  /** JSON goes straight up. CSV first shows its columns, and goes up once they are confirmed. */
  async function choose(file: File) {
    setProblem(null)
    setMapping(null)
    if (file.size > files!.maxUploadBytes) {
      setProblem(
        `${file.name} is ${formatMegabytes(file.size)}. This server accepts files up to ${formatMegabytes(files!.maxUploadBytes)}.`,
      )
      return
    }
    if (!isCsvName(file.name)) {
      await send(file)
      return
    }
    try {
      setMapping({ file, preview: await previewCsv(file) })
    } catch (cause) {
      setProblem(
        cause instanceof ApiError
          ? `${file.name} could not be read. ${cause.message}`
          : `${file.name} could not be read.`,
      )
    }
  }

  async function send(file: File, columns?: Record<string, string>) {
    setProblem(null)
    setSending({ name: file.name, sent: 0, total: file.size })
    try {
      const loaded = await uploadFile(
        file,
        (sent, total) => setSending({ name: file.name, sent, total }),
        columns,
      )
      // Into the list before it is selected, so the page never looks for a file it has not heard of.
      queryClient.setQueryData<FilesResponse>(
        ['files'],
        (current) =>
          current && {
            ...current,
            uploads: [loaded, ...current.uploads.filter((other) => other.id !== loaded.id)],
          },
      )
      setMapping(null)
      onSelect(loaded.id)
    } catch (cause) {
      setProblem(
        cause instanceof ApiError
          ? `${file.name} was not loaded. ${cause.message}`
          : `${file.name} was not loaded.`,
      )
    } finally {
      setSending(null)
    }
  }

  function removeSelected() {
    if (!selected) return
    if (!window.confirm(`Remove ${selected.fileName}? Its rates will no longer be searchable.`))
      return
    setProblem(null)
    remove.mutate(selected.id, {
      onSuccess: () => onSelect(null),
      onError: (cause) => setProblem(`${selected.fileName} was not removed. ${cause.message}`),
    })
  }

  const sent = sending !== null && sending.sent >= sending.total
  const percent =
    sending && sending.total > 0 ? Math.round((sending.sent / sending.total) * 100) : 0

  return (
    <section
      aria-label="Rate file"
      className="flex flex-wrap items-center gap-x-3 gap-y-2 border-b border-line bg-surface px-4 py-2 text-meta md:px-8"
    >
      {files.uploads.length > 0 && (
        <>
          <label htmlFor={selectId} className="font-semibold">
            Rate file
          </label>
          <Select
            id={selectId}
            className="max-w-[min(28rem,70vw)] truncate text-meta"
            value={selected ? String(selected.id) : ''}
            disabled={sending !== null}
            onChange={(event) => onSelect(event.target.value ? Number(event.target.value) : null)}
          >
            <option value="">
              {defaultFile ? `${defaultFile.fileName} (from the index)` : 'The file from the index'}
            </option>
            {files.uploads.map((file) => (
              <option key={file.id} value={file.id}>
                {file.fileName} (uploaded {file.ingestedAt.slice(0, 10)})
              </option>
            ))}
          </Select>
        </>
      )}

      {files.uploadsEnabled && (
        <>
          <Button
            size="sm"
            disabled={sending !== null || mapping !== null}
            onClick={() => picker.current?.click()}
          >
            Upload a rate file
          </Button>
          <input
            ref={picker}
            type="file"
            aria-label="Rate file to upload"
            accept=".json,.csv,.tsv,.txt,.gz,application/json,text/csv,application/gzip"
            className="sr-only"
            tabIndex={-1}
            onChange={(event) => {
              const file = event.target.files?.[0]
              // Cleared so that choosing the same file again, after a failure, is still a change.
              event.target.value = ''
              if (file) void choose(file)
            }}
          />
          {selected && sending === null && (
            <Button size="sm" disabled={remove.isPending} onClick={removeSelected}>
              Remove this file
            </Button>
          )}
        </>
      )}

      {sending ? (
        <span role="status" className="flex items-center gap-2 text-muted">
          {sent ? (
            <>
              Reading <Mono>{sending.name}</Mono> into the database…
            </>
          ) : (
            <>
              Uploading <Mono>{sending.name}</Mono> · {percent}%
            </>
          )}
        </span>
      ) : (
        files.uploadsEnabled &&
        files.uploads.length === 0 &&
        !problem &&
        !mapping && (
          <span className="text-muted">
            A Transparency in Coverage in-network file as JSON, or a CSV file with one row per rate.
            Either can be gzipped.
          </span>
        )
      )}

      {problem && (
        <p role="alert" className="basis-full font-semibold text-danger">
          {problem}
        </p>
      )}

      {mapping && (
        <div className="basis-full py-2 text-body">
          <ColumnMapper
            fileName={mapping.file.name}
            preview={mapping.preview}
            busy={sending !== null}
            onConfirm={(columns) => void send(mapping.file, columns)}
            onCancel={() => setMapping(null)}
          />
        </div>
      )}
    </section>
  )
}
