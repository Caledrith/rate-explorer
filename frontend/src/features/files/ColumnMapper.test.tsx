import { fireEvent, render, screen } from '@testing-library/react'
import { expect, test, vi } from 'vitest'
import type { CsvPreview } from '../../api/types.ts'
import { ColumnMapper } from './ColumnMapper.tsx'

const preview: CsvPreview = {
  headers: ['cpt', 'amount', 'ein', 'kind', 'notes_internal'],
  sampleRows: [['99213', '80.00', '13-1624096', 'CPT', 'x']],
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
      confidence: 'remembered',
    },
    { field: 'tin', label: 'Tax ID', required: true, column: 'ein', confidence: 'exact' },
    { field: 'npi', label: 'NPI', required: false, column: null, confidence: null },
  ],
}

function show(onConfirm = vi.fn(), onCancel = vi.fn()) {
  render(
    <ColumnMapper
      fileName="rates.csv"
      preview={preview}
      onConfirm={onConfirm}
      onCancel={onCancel}
    />,
  )
  return { onConfirm, onCancel }
}

const load = () => screen.getByRole('button', { name: 'Load file' })

test('each field starts on its suggestion, with guesses marked and a sample value shown', () => {
  show()

  expect(screen.getByLabelText('Billing code')).toHaveValue('cpt')
  expect(screen.getByLabelText('NPI')).toHaveValue('')
  expect(screen.getByText('Guessed')).toBeInTheDocument()
  expect(screen.getByText('Remembered')).toBeInTheDocument()
  expect(screen.getByText('99213')).toBeInTheDocument()
  expect(screen.getByText(/Not used: kind, notes_internal/)).toBeInTheDocument()
})

test('loading waits until every required field has a column', () => {
  const { onConfirm } = show()

  expect(load()).toBeDisabled()
  expect(screen.getByRole('status')).toHaveTextContent('Choose a column for: Code type.')

  fireEvent.change(screen.getByLabelText('Code type'), { target: { value: 'kind' } })
  expect(load()).toBeEnabled()

  fireEvent.click(load())
  expect(onConfirm).toHaveBeenCalledWith({
    billing_code: 'cpt',
    billing_code_type: 'kind',
    negotiated_rate: 'amount',
    tin: 'ein',
  })
})

test('a guess that has been changed is no longer marked as one', () => {
  show()

  fireEvent.change(screen.getByLabelText('Billing code'), { target: { value: 'kind' } })
  expect(screen.queryByText('Guessed')).not.toBeInTheDocument()
})

test('cancel leaves without loading', () => {
  const { onConfirm, onCancel } = show()

  fireEvent.click(screen.getByRole('button', { name: 'Cancel' }))
  expect(onCancel).toHaveBeenCalled()
  expect(onConfirm).not.toHaveBeenCalled()
})
