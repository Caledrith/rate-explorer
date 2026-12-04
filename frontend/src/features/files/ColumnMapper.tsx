import { useState } from 'react'
import { Button, Chip, Mono, Select } from '../../components/ui.tsx'

/** Which column the server suggests for one field, and how sure it is. */
export interface FieldSuggestion {
  field: string
  label: string
  required: boolean
  column: string | null
  confidence: 'remembered' | 'exact' | 'guessed' | null
}

/** The start of a CSV file, with a suggested column for every field. */
export interface CsvPreview {
  headers: string[]
  sampleRows: string[][]
  suggestions: FieldSuggestion[]
}

interface Props {
  fileName: string
  preview: CsvPreview
  /** Field to column header, for the fields that have a column. */
  onConfirm: (mapping: Record<string, string>) => void
  onCancel: () => void
  busy?: boolean
}

const NONE = ''

/**
 * Asks which column of a CSV file holds each value. Every field starts on the server's
 * suggestion, so a file with recognisable headers needs one click; a guess is marked so it
 * gets a look, and loading waits until the fields the app cannot work without have a column.
 */
export function ColumnMapper({ fileName, preview, onConfirm, onCancel, busy = false }: Props) {
  const [chosen, setChosen] = useState<Record<string, string>>(() =>
    Object.fromEntries(preview.suggestions.map((s) => [s.field, s.column ?? NONE])),
  )

  const sample = (column: string): string | null => {
    const index = preview.headers.indexOf(column)
    if (index < 0) return null
    return preview.sampleRows.map((row) => row[index]?.trim()).find((value) => value) ?? null
  }

  const missing = preview.suggestions.filter((s) => s.required && !chosen[s.field])
  const used = new Set(Object.values(chosen))
  const unused = preview.headers.filter((header) => !used.has(header))

  const confirm = () =>
    onConfirm(Object.fromEntries(Object.entries(chosen).filter(([, column]) => column !== NONE)))

  return (
    <section className="flex max-w-3xl flex-col gap-4 rounded-xl border border-line bg-surface p-5">
      <header className="flex flex-col gap-1">
        <h2 className="text-lead font-bold">Match the columns</h2>
        <p className="text-muted">
          <Mono>{fileName}</Mono> is a CSV file, with one row per rate per NPI. Check which column
          holds each value.
        </p>
      </header>

      <table className="w-full border-collapse text-left">
        <thead>
          <tr className="text-meta text-muted">
            <th className="py-1 pr-3 font-semibold">Value</th>
            <th className="py-1 pr-3 font-semibold">Column in the file</th>
            <th className="py-1 font-semibold">First value</th>
          </tr>
        </thead>
        <tbody>
          {preview.suggestions.map((suggestion) => {
            const column = chosen[suggestion.field] ?? NONE
            const untouched = column !== NONE && column === suggestion.column
            const value = column === NONE ? null : sample(column)
            return (
              <tr key={suggestion.field} className="border-t border-line align-middle">
                <td className="py-2 pr-3">
                  <label htmlFor={`map-${suggestion.field}`} className="font-semibold">
                    {suggestion.label}
                  </label>
                  {suggestion.required && <span className="text-meta text-muted"> (required)</span>}
                </td>
                <td className="py-2 pr-3">
                  <span className="flex flex-wrap items-center gap-2">
                    <Select
                      id={`map-${suggestion.field}`}
                      value={column}
                      onChange={(event) =>
                        setChosen((current) => ({
                          ...current,
                          [suggestion.field]: event.target.value,
                        }))
                      }
                    >
                      <option value={NONE}>Not in this file</option>
                      {preview.headers.map((header) => (
                        <option key={header} value={header}>
                          {header}
                        </option>
                      ))}
                    </Select>
                    {untouched && suggestion.confidence === 'guessed' && (
                      <Chip tone="warn">Guessed</Chip>
                    )}
                    {untouched && suggestion.confidence === 'remembered' && <Chip>Remembered</Chip>}
                  </span>
                </td>
                <td className="py-2">
                  {value ? <Mono>{value}</Mono> : <span className="text-muted">–</span>}
                </td>
              </tr>
            )
          })}
        </tbody>
      </table>

      {unused.length > 0 && (
        <p className="text-meta text-muted">
          Not used: {unused.join(', ')}. These columns stay visible on each rate's original row.
        </p>
      )}

      <div className="flex flex-wrap items-center gap-3">
        <Button variant="primary" disabled={busy || missing.length > 0} onClick={confirm}>
          {busy ? 'Loading…' : 'Load file'}
        </Button>
        <Button onClick={onCancel} disabled={busy}>
          Cancel
        </Button>
        {missing.length > 0 && (
          <p role="status" className="text-meta text-danger">
            Choose a column for: {missing.map((s) => s.label).join(', ')}.
          </p>
        )}
      </div>
    </section>
  )
}
