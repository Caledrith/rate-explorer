import { screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, expect, test, vi } from 'vitest'
import App from '../../App.tsx'
import { ApiError, uploadFile } from '../../api/client.ts'
import type { FilesResponse, StatusResponse } from '../../api/types.ts'
import {
  mockApi,
  noUploads,
  readyStatus,
  renderApp,
  searchResponse,
  uploadedFile,
} from '../../test/helpers.tsx'

// The upload itself goes through XMLHttpRequest for its progress events; everything else is fetch.
vi.mock('../../api/client.ts', async (original) => ({
  ...(await original<typeof import('../../api/client.ts')>()),
  uploadFile: vi.fn(),
}))
const upload = vi.mocked(uploadFile)

beforeEach(() => {
  // In braces: a function returned from beforeEach is run as its cleanup, and mockReset returns the mock.
  upload.mockReset()
})
afterEach(() => vi.unstubAllGlobals())

const open: FilesResponse = { ...noUploads, uploadsEnabled: true }
const withUpload: FilesResponse = { ...open, uploads: [uploadedFile] }
const rateFile = (name = 'mine.json', content = '{}') =>
  new File([content], name, { type: 'application/json' })

const bar = () => screen.findByRole('region', { name: 'Rate file' })
const chooser = () => screen.getByLabelText('Rate file to upload')

test('a server that takes no uploads and holds none shows no file bar', async () => {
  mockApi({ '/api/status': { body: readyStatus }, '/api/codes': { body: [] } })
  renderApp(<App />)

  expect(await screen.findByRole('heading', { name: 'Look up a negotiated rate' })).toBeVisible()
  expect(screen.queryByRole('region', { name: 'Rate file' })).not.toBeInTheDocument()
})

test('an uploaded file becomes the file being searched, and the code carries over', async () => {
  const api = mockApi({
    '/api/status': { body: readyStatus },
    '/api/files': { body: open },
    '/api/search': { body: searchResponse() },
  })
  upload.mockImplementation(async (_file, onProgress) => {
    onProgress(2, 2)
    return uploadedFile
  })
  const view = renderApp(<App />, '/?code=99213&npi=1111111111')

  await userEvent.setup().upload((await bar(), chooser()), rateFile())

  await waitFor(() => expect(view.location()).toBe('/?code=99213&file=7'))
  await waitFor(() => expect(api.calls.some((call) => call.includes('file=7'))).toBe(true))
  expect(upload.mock.calls[0]![0].name).toBe('mine.json')
  // The new file is in the picker and chosen, without waiting for the list to be fetched again.
  expect(screen.getByRole('combobox', { name: 'Rate file' })).toHaveValue('7')
  expect(screen.getByRole('button', { name: /File loaded/ })).toHaveTextContent('mine.json')
})

test('a file the server refuses says why and changes nothing', async () => {
  mockApi({
    '/api/status': { body: readyStatus },
    '/api/files': { body: open },
    '/api/codes': { body: [] },
  })
  upload.mockRejectedValue(new ApiError(422, 'Unexpected end-of-input (line 117, byte 3543)'))
  const view = renderApp(<App />)

  await userEvent.setup().upload((await bar(), chooser()), rateFile('cut-off.json'))

  expect(await screen.findByRole('alert')).toHaveTextContent(
    'cut-off.json was not loaded. Unexpected end-of-input (line 117, byte 3543)',
  )
  expect(view.location()).toBe('/')
  expect(screen.getByRole('button', { name: 'Upload a rate file' })).toBeEnabled()
})

test('a file over the limit is refused before any of it is sent', async () => {
  mockApi({
    '/api/status': { body: readyStatus },
    '/api/files': { body: { ...open, maxUploadBytes: 3 } },
    '/api/codes': { body: [] },
  })
  renderApp(<App />)

  await userEvent.setup().upload((await bar(), chooser()), rateFile('big.json', '{"a":1}'))

  expect(await screen.findByRole('alert')).toHaveTextContent('This server accepts files up to')
  expect(upload).not.toHaveBeenCalled()
})

test('the picker switches files, and an upload can be removed', async () => {
  const api = mockApi({
    '/api/status': { body: readyStatus },
    '/api/files': { body: withUpload },
    '/api/search': { body: searchResponse() },
    'DELETE /api/files/7': { status: 204, body: null },
  })
  vi.stubGlobal('confirm', vi.fn().mockReturnValue(true))
  const view = renderApp(<App />, '/?code=99213')
  const user = userEvent.setup()

  const picker = within(await bar()).getByRole('combobox', { name: 'Rate file' })
  expect(picker).toHaveValue('')
  // Only an upload can be removed.
  expect(screen.queryByRole('button', { name: 'Remove this file' })).not.toBeInTheDocument()

  await user.selectOptions(picker, 'mine.json (uploaded 2026-01-16)')
  await waitFor(() => expect(view.location()).toBe('/?code=99213&file=7'))

  await user.click(screen.getByRole('button', { name: 'Remove this file' }))
  await waitFor(() => expect(api.calls).toContain('DELETE /api/files/7'))
  await waitFor(() => expect(view.location()).toBe('/?code=99213'))
})

test('a link to an upload that is gone says so and offers the file from the index', async () => {
  mockApi({
    '/api/status': { body: readyStatus },
    '/api/files': { body: open },
    '/api/codes': { body: [] },
  })
  const view = renderApp(<App />, '/?file=99')

  expect(await screen.findByRole('heading', { name: 'That file is not loaded' })).toBeVisible()
  expect(screen.getByRole('button', { name: 'Search' })).toBeDisabled()

  await userEvent.setup().click(screen.getByRole('button', { name: 'Use the file from the index' }))
  await waitFor(() => expect(view.location()).toBe('/'))
  expect(await screen.findByRole('heading', { name: 'Look up a negotiated rate' })).toBeVisible()
})

test('an upload can be searched even when the file from the index failed to load', async () => {
  const failed: StatusResponse = {
    ...readyStatus,
    state: 'failed',
    error: { kind: 'fetch', message: 'Connection refused' },
    file: null,
  }
  mockApi({
    '/api/status': { body: failed },
    '/api/files': { body: withUpload },
    '/api/codes': { body: [] },
  })
  renderApp(<App />, '/?file=7')

  expect(await screen.findByRole('heading', { name: 'Look up a negotiated rate' })).toBeVisible()
  expect(screen.getByText(/what Second Health Plan has agreed to pay/)).toBeVisible()
  expect(screen.queryByRole('alert')).not.toBeInTheDocument()
  expect(screen.getByRole('button', { name: 'Search' })).toBeEnabled()
})

test('a CSV file shows its columns first, and loads with the mapping once they are confirmed', async () => {
  const api = mockApi({
    '/api/status': { body: readyStatus },
    '/api/files': { body: open },
    '/api/search': { body: searchResponse() },
    'POST /api/files/preview': {
      body: {
        headers: ['cpt', 'kind', 'amount', 'ein'],
        sampleRows: [['99213', 'CPT', '80.00', '13-1624096']],
        suggestions: [
          {
            field: 'billing_code',
            label: 'Billing code',
            required: true,
            column: 'cpt',
            confidence: 'guessed',
          },
          {
            field: 'billing_code_type',
            label: 'Code type',
            required: true,
            column: null,
            confidence: null,
          },
          {
            field: 'negotiated_rate',
            label: 'Negotiated rate',
            required: true,
            column: 'amount',
            confidence: 'guessed',
          },
          { field: 'tin', label: 'Tax ID', required: true, column: 'ein', confidence: 'exact' },
        ],
      },
    },
  })
  upload.mockResolvedValue({ ...uploadedFile, fileName: 'rates.csv', format: 'csv' })
  const view = renderApp(<App />, '/?code=99213')
  const user = userEvent.setup()

  await user.upload((await bar(), chooser()), new File(['cpt,kind,amount,ein\n'], 'rates.csv'))

  // Nothing is sent until the columns are confirmed, and one required column is still missing.
  expect(await screen.findByRole('heading', { name: 'Match the columns' })).toBeVisible()
  expect(api.calls.some((call) => call.includes('/api/files/preview'))).toBe(true)
  expect(upload).not.toHaveBeenCalled()
  expect(screen.getByRole('button', { name: 'Load file' })).toBeDisabled()

  await user.selectOptions(screen.getByLabelText('Code type'), 'kind')
  await user.click(screen.getByRole('button', { name: 'Load file' }))

  await waitFor(() => expect(view.location()).toBe('/?code=99213&file=7'))
  expect(upload.mock.calls[0]![2]).toEqual({
    billing_code: 'cpt',
    billing_code_type: 'kind',
    negotiated_rate: 'amount',
    tin: 'ein',
  })
  expect(screen.queryByRole('heading', { name: 'Match the columns' })).not.toBeInTheDocument()
})

test('a CSV file that cannot be read says why, and cancelling the mapping sends nothing', async () => {
  mockApi({
    '/api/status': { body: readyStatus },
    '/api/files': { body: open },
    '/api/codes': { body: [] },
    'POST /api/files/preview': { status: 422, body: { message: 'The file has no header row.' } },
  })
  renderApp(<App />)

  await userEvent.setup().upload((await bar(), chooser()), new File([''], 'empty.csv'))

  expect(await screen.findByRole('alert')).toHaveTextContent(
    'empty.csv could not be read. The file has no header row.',
  )
  expect(upload).not.toHaveBeenCalled()
})
