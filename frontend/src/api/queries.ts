import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useSearchParams } from 'react-router'
import { ApiError, deleteRequest, getJson, postJson, withQuery } from './client.ts'
import type {
  CodeInfo,
  FilesResponse,
  RateDetail,
  SearchResponse,
  SortOrder,
  StatusResponse,
} from './types.ts'

/** A search as the API takes it. Values are already validated and normalized. */
export interface SearchParams {
  code: string
  npi?: string
  ein?: string
  /** Text the provider's name must contain. */
  name?: string
  billingClass?: string
  sort: SortOrder
  page: number
}

export const PAGE_SIZE = 25

/** Whether the rate file is loading, loaded or failed. Polls while a load is running. */
export function useStatus() {
  return useQuery<StatusResponse, ApiError>({
    queryKey: ['status'],
    queryFn: ({ signal }) => getJson('/api/status', signal),
    staleTime: 0,
    refetchInterval: (query) => {
      if (query.state.error) return 5000
      return query.state.data?.state === 'loading' ? 700 : false
    },
  })
}

/**
 * The uploaded file being read, from `file` in the address bar, or null for the file the
 * index points to. Every request below follows it, so a shared link opens the same file.
 */
export function useFileId(): number | null {
  const [params] = useSearchParams()
  const id = Number(params.get('file'))
  return Number.isInteger(id) && id > 0 ? id : null
}

/** The uploaded files and whether this server accepts more. */
export function useFiles() {
  return useQuery<FilesResponse, ApiError>({
    queryKey: ['files'],
    queryFn: ({ signal }) => getJson('/api/files', signal),
  })
}

/** Removes an uploaded file from the server and from the list on screen. */
export function useRemoveUpload() {
  const queryClient = useQueryClient()
  return useMutation<void, ApiError, number>({
    mutationFn: (id) => deleteRequest(`/api/files/${id}`),
    onSuccess: (_, id) => {
      queryClient.setQueryData<FilesResponse>(
        ['files'],
        (files) => files && { ...files, uploads: files.uploads.filter((file) => file.id !== id) },
      )
    },
    onSettled: () => queryClient.invalidateQueries({ queryKey: ['files'] }),
  })
}

export function useSearch(params: SearchParams | null) {
  const file = useFileId()
  return useQuery<SearchResponse, ApiError>({
    queryKey: ['search', file, params],
    enabled: params !== null,
    queryFn: ({ signal }) =>
      getJson(
        withQuery('/api/search', {
          code: params!.code,
          npi: params!.npi,
          ein: params!.ein,
          name: params!.name,
          class: params!.billingClass,
          sort: params!.sort,
          page: params!.page,
          pageSize: PAGE_SIZE,
          file,
        }),
        signal,
      ),
    // Whatever was on screen stays there until the next answer arrives, for a new code as
    // much as for a new page. Answers usually take milliseconds, so swapping to a placeholder
    // and back would only flash; `isPlaceholderData` tells the view it is showing the old one.
    placeholderData: (previous) => previous,
  })
}

export function useRateDetail(id: string | null) {
  const file = useFileId()
  return useQuery<RateDetail, ApiError>({
    queryKey: ['rate', file, id],
    enabled: id !== null,
    queryFn: ({ signal }) =>
      getJson(withQuery(`/api/rates/${encodeURIComponent(id!)}`, { file }), signal),
    // Moving from one rate to another keeps the first on screen until the second arrives.
    placeholderData: (previous) => previous,
  })
}

/** Codes in the file starting with what has been typed; the most common codes when nothing has. */
export function useCodeSuggestions(prefix: string, enabled: boolean) {
  const file = useFileId()
  return useQuery<CodeInfo[], ApiError>({
    queryKey: ['codes', file, prefix],
    enabled,
    queryFn: ({ signal }) => getJson(withQuery('/api/codes', { prefix, limit: 8, file }), signal),
    staleTime: Infinity,
    // While the next prefix loads, the list keeps showing the last one instead of blinking shut.
    placeholderData: (previous) => previous,
  })
}

/** Asks the server to load the rate file again, then follows its progress. */
export function useReload() {
  const queryClient = useQueryClient()
  return useMutation<{ started: boolean }, ApiError>({
    mutationFn: () => postJson('/api/reload'),
    onSettled: () => queryClient.invalidateQueries({ queryKey: ['status'] }),
  })
}
