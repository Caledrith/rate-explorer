import { useCallback, useMemo } from 'react'
import { useSearchParams } from 'react-router'
import type { SearchParams } from '../../api/queries.ts'
import type { SortOrder } from '../../api/types.ts'
import type { ValidSearch } from './validation.ts'

const SORTS: SortOrder[] = ['name', 'rate_asc', 'rate_desc']

/**
 * The address bar is the single source of truth for what is being searched and which
 * rate is open. That makes every result shareable and makes Back and Forward work.
 *
 *   ?code=99213&npi=1881777464&class=professional&sort=rate_desc&page=2&rate=179548-141637021
 *
 * `file` names an uploaded file to read instead of the one the index points to; see useFileId.
 */
export function useSearchState() {
  const [params, setParams] = useSearchParams()

  const search = useMemo<SearchParams | null>(() => {
    const code = params.get('code')?.trim()
    if (!code) return null
    const sort = params.get('sort') as SortOrder | null
    const page = Number(params.get('page'))
    return {
      code,
      npi: params.get('npi') ?? undefined,
      ein: params.get('ein') ?? undefined,
      name: params.get('name')?.trim() || undefined,
      billingClass: params.get('class') ?? undefined,
      sort: sort && SORTS.includes(sort) ? sort : 'name',
      page: Number.isInteger(page) && page >= 1 ? page : 1,
    }
  }, [params])

  const selectedRate = params.get('rate')

  /** Starts a new search. Everything that depended on the old one is cleared. */
  const submit = useCallback(
    (next: ValidSearch) => {
      setParams((current) => {
        const fresh = new URLSearchParams({ code: next.code })
        if (next.npi) fresh.set('npi', next.npi)
        if (next.ein) fresh.set('ein', next.ein)
        // A new search is still a search of the same file.
        const file = current.get('file')
        if (file) fresh.set('file', file)
        return fresh
      })
    },
    [setParams],
  )

  /** Changes one refinement of the current search. Any change returns to the first page. */
  const refine = useCallback(
    (
      change: {
        billingClass?: string | null
        sort?: SortOrder
        page?: number
        name?: string | null
      },
      // Typing in a filter replaces the current history entry instead of adding one per pause.
      { replace = false } = {},
    ) => {
      setParams(
        (current) => {
          const next = new URLSearchParams(current)
          const set = (key: string, value: string | null) =>
            value ? next.set(key, value) : next.delete(key)
          if ('billingClass' in change) set('class', change.billingClass ?? null)
          if ('name' in change) set('name', change.name ?? null)
          if (change.sort) set('sort', change.sort === 'name' ? null : change.sort)
          set('page', change.page && change.page > 1 ? String(change.page) : null)
          // The open rate may not be on the list any more.
          next.delete('rate')
          return next
        },
        { replace },
      )
    },
    [setParams],
  )

  /** Drops the NPI, EIN and name but keeps the code, class and sort. */
  const clearProviderFilter = useCallback(() => {
    setParams((current) => {
      const next = new URLSearchParams(current)
      for (const key of ['npi', 'ein', 'name', 'page', 'rate']) next.delete(key)
      return next
    })
  }, [setParams])

  const selectRate = useCallback(
    (id: string | null) => {
      setParams((current) => {
        const next = new URLSearchParams(current)
        if (id) next.set('rate', id)
        else next.delete('rate')
        return next
      })
    },
    [setParams],
  )

  /**
   * Switches to another file; null is the one the index points to. The code carries over,
   * since looking the same code up in two files is the reason to switch. Providers, pages and
   * the open rate belong to the file being left.
   */
  const selectFile = useCallback(
    (id: number | null) => {
      setParams((current) => {
        const next = new URLSearchParams()
        const code = current.get('code')
        if (code) next.set('code', code)
        if (id !== null) next.set('file', String(id))
        return next
      })
    },
    [setParams],
  )

  return { search, selectedRate, submit, refine, clearProviderFilter, selectRate, selectFile }
}
