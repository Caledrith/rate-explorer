import { useRef, useState } from 'react'
import { useFileId, useFiles, useStatus } from './api/queries.ts'
import type { SourceFile } from './api/types.ts'
import { Button, Notice } from './components/ui.tsx'
import { FileBar } from './features/files/FileBar.tsx'
import { useOpenRate } from './features/detail/useOpenRate.ts'
import { ResultsView } from './features/results/ResultsView.tsx'
import { SearchForm } from './features/search/SearchForm.tsx'
import { useSearchState } from './features/search/useSearchState.ts'
import { FileFailed, FileLoading, ServerUnreachable } from './features/states/FileStates.tsx'
import { DataReport, Welcome } from './features/status/DataReport.tsx'

export default function App() {
  const status = useStatus()
  const files = useFiles()
  const { search, selectedRate, submit, refine, clearProviderFilter, selectRate, selectFile } =
    useSearchState()

  // What is drawn follows the address bar through a cross-fade; see useOpenRate.
  const openRate = useOpenRate(selectedRate)

  // The file being read: an upload when the address names one, else the file from the index.
  const defaultFile = status.data?.state === 'ready' ? status.data.file : null
  const uploadId = useFileId()
  const upload = files.data?.uploads.find((candidate) => candidate.id === uploadId) ?? null
  const file = uploadId === null ? defaultFile : upload
  // A link to an upload that has since been removed, or that this server never had.
  const uploadMissing = uploadId !== null && !upload && (files.data !== undefined || files.isError)

  const about = useRef<HTMLDetailsElement>(null)
  function showAbout() {
    if (!about.current) return
    about.current.open = true
    // Optional call: not every environment implements scrollIntoView.
    about.current.scrollIntoView?.({ block: 'start' })
  }
  const ready = file !== null
  // On narrow screens an open rate takes the whole screen; see MatchPanel.
  const behindPanel = search && openRate && ready ? 'max-xl:hidden' : ''

  const start = file && <Welcome file={file} onSearchCode={(code) => submit({ code })} />
  // Once the start screen has been shown, the first search keeps it in place while it
  // loads. A page opened straight onto a search has nothing to keep.
  const [startShown, setStartShown] = useState(false)
  if (start && !search && !startShown) setStartShown(true)

  // What a loaded file shows: the results of the search in the address bar, or the start screen.
  const searchable = search ? (
    <ResultsView
      search={search}
      selectedRate={openRate}
      onSearchCode={(code) => submit({ code })}
      onRefine={refine}
      onClearProvider={clearProviderFilter}
      onSelectRate={selectRate}
      before={startShown ? start : undefined}
    />
  ) : (
    start
  )

  return (
    <div className="flex min-h-dvh flex-col">
      <header className={`border-b border-line bg-surface ${behindPanel}`}>
        <div className="flex flex-wrap items-start gap-x-6 gap-y-3 px-4 py-3 md:px-8">
          <a
            href="/"
            className="order-1 text-lead font-bold text-ink no-underline md:mt-[1.6875rem]"
          >
            Rate Explorer
          </a>
          <SearchForm applied={search} ready={ready} onSubmit={submit} />
          <StatusText
            state={
              uploadId === null
                ? status.data?.state
                : upload
                  ? 'ready'
                  : uploadMissing
                    ? 'failed'
                    : 'loading'
            }
            unreachable={status.isError}
            file={file}
            onShowFile={showAbout}
          />
        </div>
      </header>

      {!(status.isError && !status.data) && (
        <div className={behindPanel}>
          <FileBar
            files={files.data}
            defaultFile={defaultFile}
            selectedId={upload?.id ?? null}
            onSelect={selectFile}
          />
        </div>
      )}

      <main className="flex-1 px-4 py-5 md:px-8">
        {status.isError && !status.data ? (
          <ServerUnreachable onRetry={() => void status.refetch()} />
        ) : !status.data ? null : uploadMissing ? (
          <Notice
            title="That file is not loaded"
            actions={<Button onClick={() => selectFile(null)}>Use the file from the index</Button>}
          >
            <p>
              This link points to an uploaded rate file that is not on the server. It may have been
              removed since the link was made.
            </p>
          </Notice>
        ) : uploadId !== null ? (
          // An upload is searchable whatever became of the file from the index.
          file && searchable
        ) : status.data.state === 'failed' ? (
          <FileFailed status={status.data} />
        ) : !file ? (
          <FileLoading status={status.data} />
        ) : (
          searchable
        )}
      </main>

      {file && (
        <div className={behindPanel}>
          <DataReport
            file={file}
            // The warning is about the file from the index, so it is not shown over an upload.
            warning={uploadId === null ? (status.data?.warning ?? null) : null}
            detailsRef={about}
          />
        </div>
      )}
    </div>
  )
}

function StatusText({
  state,
  unreachable,
  file,
  onShowFile,
}: {
  state: 'loading' | 'ready' | 'failed' | undefined
  unreachable: boolean
  file: SourceFile | null
  onShowFile: () => void
}) {
  const text = unreachable
    ? 'Server not answering'
    : state === 'ready'
      ? 'File loaded'
      : state === 'failed'
        ? 'File not loaded'
        : 'Loading rate file'
  const bad = unreachable || state === 'failed'
  // Which file, in a few words: the plans it covers and its date. The rest is one click away.
  const which = !file
    ? ''
    : file.origin === 'upload'
      ? file.fileName
      : [
          file.planGroupLabel && `${file.planGroupLabel} plans`,
          file.lastUpdatedOn && `dated ${file.lastUpdatedOn}`,
        ]
          .filter(Boolean)
          .join(', ')
  return (
    <span
      role="status"
      // Between md and lg the search form fills the row. "File loaded" is the unremarkable
      // case, so it steps aside there instead of taking a row of its own.
      className={`order-2 ml-auto text-meta md:order-3 md:mt-[1.875rem] ${bad ? 'font-semibold text-danger' : 'text-muted'} ${state === 'ready' ? 'md:max-lg:hidden' : ''}`}
    >
      {file && !unreachable ? (
        <button
          type="button"
          onClick={onShowFile}
          className="rounded text-muted underline decoration-line-strong underline-offset-2 hover:text-ink"
        >
          <span>{text}</span>
          {which && <span className="hidden xl:inline">: {which}</span>}
          <span className="sr-only">. About this data</span>
        </button>
      ) : (
        text
      )}
    </span>
  )
}
