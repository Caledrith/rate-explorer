import type { CsvPreview, FieldError, SourceFile } from './types.ts'

/**
 * Any failed request, in one shape. status 0 means the request never got an answer
 * (server down, network gone); otherwise it is the HTTP status.
 */
export class ApiError extends Error {
  readonly status: number
  readonly fields: FieldError[]

  constructor(status: number, message: string, fields: FieldError[] = []) {
    super(message)
    this.name = 'ApiError'
    this.status = status
    this.fields = fields
  }

  get isNetworkFailure() {
    return this.status === 0
  }
}

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  let response: Response
  try {
    response = await fetch(path, { ...init, headers: { Accept: 'application/json' } })
  } catch (cause) {
    // An aborted request is a cancellation, not a failure to report.
    if (cause instanceof DOMException && cause.name === 'AbortError') throw cause
    throw new ApiError(0, 'The server did not respond.')
  }

  if (response.status === 204) return undefined as T
  const body: unknown = await response.json().catch(() => null)
  if (!response.ok) {
    const problem = (body ?? {}) as { message?: string; fields?: FieldError[] }
    throw new ApiError(
      response.status,
      problem.message ?? `The server answered ${response.status}.`,
      problem.fields ?? [],
    )
  }
  if (body === null) throw new ApiError(response.status, 'The server sent an unreadable answer.')
  return body as T
}

export function getJson<T>(path: string, signal?: AbortSignal): Promise<T> {
  return request<T>(path, { signal })
}

export function postJson<T>(path: string): Promise<T> {
  return request<T>(path, { method: 'POST' })
}

export function deleteRequest(path: string): Promise<void> {
  return request<void>(path, { method: 'DELETE' })
}

/**
 * Sends a rate file as the request body and resolves once the server has loaded it.
 * This is the one request made without fetch, which cannot report how much has been sent.
 */
export function uploadFile(
  file: File,
  onProgress: (sent: number, total: number) => void,
  /** For a CSV file: which column each field is read from. */
  mapping?: Record<string, string>,
): Promise<SourceFile> {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest()
    xhr.open(
      'POST',
      withQuery('/api/files', { name: file.name, mapping: mapping && JSON.stringify(mapping) }),
    )
    xhr.setRequestHeader('Accept', 'application/json')
    xhr.upload.onprogress = (event) => {
      if (event.lengthComputable) onProgress(event.loaded, event.total)
    }
    xhr.onerror = () => reject(new ApiError(0, 'The server did not respond.'))
    xhr.onload = () => {
      let body: unknown = null
      try {
        body = JSON.parse(xhr.responseText)
      } catch {
        // A proxy in front of the API answers some failures in HTML.
      }
      if (xhr.status >= 200 && xhr.status < 300 && body !== null) {
        resolve(body as SourceFile)
        return
      }
      const message =
        (body as { message?: string } | null)?.message ??
        (xhr.status === 413
          ? 'The file is larger than this server accepts.'
          : `The server answered ${xhr.status}.`)
      reject(new ApiError(xhr.status, message))
    }
    xhr.send(file)
  })
}

/** Enough of a CSV file for its header row and first few rows, without sending the rest. */
const PREVIEW_BYTES = 64 * 1024

/** Sends the start of a CSV file and gets back its columns with a suggested mapping. */
export function previewCsv(file: File): Promise<CsvPreview> {
  return request<CsvPreview>(
    withQuery('/api/files/preview', { truncated: String(file.size > PREVIEW_BYTES) }),
    { method: 'POST', body: file.slice(0, PREVIEW_BYTES) },
  )
}

/** Whether a chosen file is CSV, going by its name: rates.csv, rates.tsv, rates.csv.gz. */
export function isCsvName(name: string): boolean {
  return /\.(csv|tsv|txt)(\.gz)?$/i.test(name)
}

/** Builds a query string, leaving out empty values. */
export function withQuery(
  path: string,
  params: Record<string, string | number | null | undefined>,
) {
  const search = new URLSearchParams()
  for (const [key, value] of Object.entries(params)) {
    if (value !== null && value !== undefined && value !== '') search.set(key, String(value))
  }
  const text = search.toString()
  return text ? `${path}?${text}` : path
}
