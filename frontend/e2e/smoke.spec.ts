import { expect, test, type Page } from '@playwright/test'
import { readFileSync } from 'node:fs'

async function searchFor(page: Page, fields: { code?: string; npi?: string; ein?: string }) {
  if (fields.code !== undefined) await page.getByLabel(/Billing code/).fill(fields.code)
  if (fields.npi !== undefined) await page.getByLabel(/Provider NPI/).fill(fields.npi)
  if (fields.ein !== undefined) await page.getByLabel(/Provider EIN/).fill(fields.ein)
  await page.getByRole('button', { name: 'Search' }).click()
}

test.beforeEach(async ({ page }) => {
  await page.goto('/')
  // The backend loads the rate file in the background after it starts.
  await expect(page.getByText('File loaded')).toBeVisible({ timeout: 60_000 })
})

test('search by code, open a rate, and trace it to the file', async ({ page }) => {
  await searchFor(page, { code: '99213' })

  await expect(page.getByRole('heading', { level: 1 })).toContainText('99213')
  await expect(page.getByText(/3 providers · 6 rates/)).toBeVisible()
  await expect(page.getByRole('heading', { name: 'Alpha Clinic' })).toBeVisible()
  // Only the two facility rates are badged; the four filed as CPT 99213 are not.
  await expect(page.getByText('Revenue code 510')).toHaveCount(2)

  const alpha = page.getByRole('listitem').filter({ hasText: 'Alpha Clinic' })
  await alpha.getByRole('button', { name: /\$300\.00/ }).click()

  const panel = page.getByRole('complementary', { name: 'Why this matched' })
  await expect(panel).toContainText('This rate is filed under revenue code 510')
  await expect(panel).toContainText('The file records this price 2 times')
  await expect(panel).toContainText('in_network[1]')
  await expect(page).toHaveURL(/rate=/)

  // The open rate is part of the address, so a reload lands on the same view.
  await page.reload()
  await expect(panel).toContainText('negotiated_rates[0].negotiated_prices[0]')

  await page.keyboard.press('Escape')
  await expect(panel).toBeHidden()
  await expect(page).not.toHaveURL(/rate=/)
})

test('the first search keeps the start screen until the results are ready', async ({ page }) => {
  // Hold the answer back, as a slow connection would.
  let release!: () => void
  const held = new Promise<void>((resolve) => (release = resolve))
  await page.route('**/api/search?*', async (route) => {
    await held
    await route.continue()
  })
  const start = page.getByRole('heading', { name: 'Look up a negotiated rate' })
  await expect(start).toBeVisible()

  await searchFor(page, { code: '99213' })

  // The page is not emptied while it waits.
  await expect(page.getByText('Searching for 99213…')).toBeAttached()
  await expect(start).toBeVisible()

  release()
  await expect(page.getByRole('heading', { name: 'Alpha Clinic' })).toBeVisible()
  await expect(start).toBeHidden()
})

test('opening a rate leaves it where it was on screen, beside a panel that does not grow', async ({
  page,
}) => {
  // Wide enough for the panel to sit beside the list, and short enough that the page scrolls.
  await page.setViewportSize({ width: 1280, height: 420 })
  // Hold the detail back, to measure the panel while it is still loading.
  let release!: () => void
  const held = new Promise<void>((resolve) => (release = resolve))
  await page.route('**/api/rates/*', async (route) => {
    await held
    await route.continue()
  })
  await searchFor(page, { code: '99213' })

  const rate = page.getByRole('listitem').filter({ hasText: 'Gamma Health' }).getByRole('button')
  const list = page.getByRole('list').filter({ has: rate })
  await rate.scrollIntoViewIfNeeded()
  const listBefore = (await list.boundingBox())!
  // Note where the rate is at the instant it is clicked: clicking may scroll it first.
  await rate.evaluate((button) => {
    button.addEventListener(
      'click',
      () =>
        document.body.setAttribute('data-top-at-click', String(button.getBoundingClientRect().top)),
      { capture: true, once: true },
    )
  })

  await rate.click()
  const topBefore = Number(await page.locator('body').getAttribute('data-top-at-click'))
  const panel = page.getByRole('complementary', { name: 'Why this matched' })
  await expect(panel).toBeVisible()
  await expect(panel.getByText('Loading this rate…')).toBeAttached()
  const loadingHeight = (await panel.boundingBox())!.height

  // The panel took room from the list, so the rows above re-wrapped and grew...
  const listAfter = (await list.boundingBox())!
  expect(listAfter.width).toBeLessThan(listBefore.width)
  expect(listAfter.height).toBeGreaterThan(listBefore.height)
  // ...yet the rate that was clicked is where it was.
  expect(Math.abs((await rate.boundingBox())!.y - topBefore)).toBeLessThanOrEqual(1)

  release()
  await expect(panel).toContainText('This rate is filed as CPT 99213')
  expect((await panel.boundingBox())!.height).toBe(loadingHeight)
  expect(Math.abs((await rate.boundingBox())!.y - topBefore)).toBeLessThanOrEqual(1)
})

test('part of a provider name narrows the list as it is typed', async ({ page }) => {
  await searchFor(page, { code: '99213' })
  const name = page.getByRole('searchbox', { name: 'Provider name' })

  await name.fill('gam')
  await expect(page.getByRole('heading', { name: 'Alpha Clinic' })).toBeHidden()
  await expect(page.getByRole('heading', { name: 'Gamma Health' })).toBeVisible()
  await expect(page).toHaveURL(/name=gam/)
  // The box is not rebuilt as the list changes, so typing can go on.
  await expect(name).toBeFocused()

  // A name nobody has says so, and leaves the box there to correct.
  await name.fill('zebra')
  await expect(
    page.getByRole('heading', { name: 'No 99213 rates for a provider with that name' }),
  ).toBeVisible()
  await expect(
    page.getByText('No provider in this file has a name containing "zebra".'),
  ).toBeVisible()

  await name.fill('')
  await expect(page.getByRole('heading', { name: 'Alpha Clinic' })).toBeVisible()
  await expect(page).not.toHaveURL(/name=/)
})

test('with a rate open, the arrow keys move to the next rate', async ({ page }) => {
  await searchFor(page, { code: '99213' })
  const alpha = page.getByRole('listitem').filter({ hasText: 'Alpha Clinic' })
  await alpha.getByRole('button', { name: /\$50\.00/ }).click()
  const panel = page.getByRole('complementary', { name: 'Why this matched' })
  await expect(panel).toContainText('$50.00')
  // The rate is placed among every provider's rates for the code.
  await expect(panel.getByRole('figure')).toContainText('below the median of $60.00')

  await page.keyboard.press('ArrowDown')
  await expect(panel).toContainText('$70.00')
  await expect(alpha.getByRole('button', { name: /\$70\.00/ })).toHaveAttribute(
    'aria-pressed',
    'true',
  )

  await page.keyboard.press('ArrowUp')
  await expect(panel).toContainText('$50.00')
})

test('the header says which file is loaded and opens the details', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 720 })
  const loaded = page.getByRole('button', { name: /File loaded/ })
  await expect(loaded).toContainText('Example Care plans, dated 2026-01-15')

  await loaded.click()

  await expect(page.getByText(/Rates come from one Transparency in Coverage/)).toBeVisible()
})

test('an NPI narrows providers and hides rates that do not apply to it', async ({ page }) => {
  await searchFor(page, { code: '99213', npi: '1111111111' })

  await expect(page.getByRole('heading', { name: 'Alpha Clinic' })).toBeVisible()
  await expect(page.getByRole('heading', { name: 'Beta Hospital' })).toHaveCount(0)
  await expect(
    page.getByText("1 more rate applies only to this provider's other NPIs."),
  ).toBeVisible()

  await page.getByRole('button', { name: 'Clear provider filter' }).click()
  await expect(page.getByRole('heading', { name: 'Beta Hospital' })).toBeVisible()
})

test('empty results explain themselves and offer a way out', async ({ page }) => {
  // A provider that is in the file but has no rate for this code.
  await searchFor(page, { code: '99213', ein: '44-4444444' })
  await expect(
    page.getByRole('heading', { name: 'No 99213 rates for this provider' }),
  ).toBeVisible()
  await expect(page.getByText(/in this file as Delta Practice/)).toBeVisible()
  await page.getByRole('button', { name: 'Clear provider filter' }).click()
  await expect(page.getByRole('heading', { name: 'Gamma Health' })).toBeVisible()

  // A code that is not in the file suggests the closest ones.
  await searchFor(page, { code: '99216' })
  await expect(page.getByRole('heading', { name: 'No rates for 99216' })).toBeVisible()
  await page.getByRole('button', { name: '99214', exact: true }).click()
  await expect(page.getByRole('heading', { level: 1 })).toContainText('99214')
  await expect(page.getByRole('heading', { name: 'Gamma Health' })).toBeVisible()
})

test('typing a code offers the codes in the file, and picking one searches for it', async ({
  page,
}) => {
  const code = page.getByRole('combobox', { name: /Billing code/ })
  await code.pressSequentially('992')

  const list = page.getByRole('listbox', { name: 'Billing codes in this file' })
  await expect(list.getByRole('option')).toHaveText([/99213.*3 providers/, /99214/])

  // By keyboard: down to the second, Enter.
  await page.keyboard.press('ArrowDown')
  await page.keyboard.press('ArrowDown')
  await page.keyboard.press('Enter')
  await expect(page.getByRole('heading', { level: 1 })).toContainText('99214')
  await expect(list).toBeHidden()

  // By mouse.
  await code.fill('9921')
  await list.getByRole('option', { name: /99213/ }).click()
  await expect(page.getByRole('heading', { level: 1 })).toContainText('99213')
})

test('invalid input is caught beside the field', async ({ page }) => {
  await searchFor(page, { code: '99213', npi: '18817774' })

  await expect(page.getByText('An NPI has 10 digits. This has 8.')).toBeVisible()
  await expect(page).not.toHaveURL(/code=/)
})

test('an answer the page cannot draw leaves a message, not a blank page', async ({ page }) => {
  // A 200 with the wrong shape is the one failure no request handler can catch.
  await page.route('**/api/search?*', (route) => route.fulfill({ json: {} }))
  await searchFor(page, { code: '99213' })

  await expect(page.getByRole('alert')).toContainText('This page hit a problem')

  // The search is in the address bar, so reloading brings it back once the answer is right.
  await page.unroute('**/api/search?*')
  await page.getByRole('button', { name: 'Reload the page' }).click()
  await expect(page.getByRole('heading', { level: 1 })).toContainText('99213')
  await expect(page.getByRole('heading', { name: 'Alpha Clinic' })).toBeVisible()
})

test('at phone width the search collapses and the detail takes the screen', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 })
  await searchFor(page, { code: '99213' })

  await expect(page.getByRole('button', { name: 'Edit search' })).toBeVisible()
  await expect(page.getByLabel(/Billing code/)).toBeHidden()

  // The note on reading the list hangs from a "?" in the middle of a line. It has to
  // stay on the screen rather than widen the page.
  await page.getByRole('button', { name: 'How to read this list' }).click()
  const note = await page.getByText(/Each rate is compared with the median/).boundingBox()
  expect(note!.x).toBeGreaterThanOrEqual(0)
  expect(note!.x + note!.width).toBeLessThanOrEqual(390)
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBe(390)
  await page.keyboard.press('Escape')

  await page.getByRole('listitem').filter({ hasText: 'Gamma Health' }).getByRole('button').click()
  const panel = page.getByRole('complementary', { name: 'Why this matched' })
  await expect(panel).toContainText('This rate is filed as CPT 99213')
  const box = await panel.boundingBox()
  expect(box?.width).toBe(390)

  await panel.getByRole('button', { name: /Results/ }).click()
  await expect(panel).toBeHidden()

  // Nothing scrolls sideways.
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBe(390)
})

test('an open rate sits beside the list only where the list still has room', async ({ page }) => {
  // Wide enough for the table, but not for the table and the panel side by side.
  await page.setViewportSize({ width: 1100, height: 800 })
  await searchFor(page, { code: '99213' })
  await page.getByRole('listitem').filter({ hasText: 'Gamma Health' }).getByRole('button').click()

  const panel = page.getByRole('complementary', { name: 'Why this matched' })
  await expect(panel).toBeVisible()
  // The panel takes the screen; squeezing the list in beside it left its columns unreadable.
  await expect(page.getByRole('heading', { name: 'Gamma Health' })).toBeHidden()
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBe(1100)

  await page.setViewportSize({ width: 1280, height: 800 })
  await expect(panel).toBeVisible()
  await expect(page.getByRole('heading', { name: 'Gamma Health' })).toBeVisible()

  // Beside the panel the list is narrow, so it drops the "Filed under" column and puts the
  // badge under the setting text. With the panel closed the column is back.
  const filedUnderHeading = page.getByRole('button', { name: 'What the Filed under column means' })
  await expect(filedUnderHeading).toBeHidden()
  await expect(page.getByText('Revenue code 510').first()).toBeVisible()
  await page.keyboard.press('Escape')
  await expect(panel).toBeHidden()
  await expect(filedUnderHeading).toBeVisible()
})

test('a rate file uploaded from the browser can be searched, traced and removed', async ({
  page,
}) => {
  // The fixture under another publisher's name: a different file with the same rates.
  const text = readFileSync('../backend/src/test/resources/fixtures/in-network.json', 'utf8')
  const second = text.replace('Example Health Plan', 'Second Health Plan')
  const chooser = page.getByLabel('Rate file to upload')

  await chooser.setInputFiles({
    name: 'second-plan.json',
    mimeType: 'application/json',
    buffer: Buffer.from(second),
  })

  // The upload becomes the file being read, and the address says so.
  await expect(page).toHaveURL(/file=\d+/)
  await expect(page.getByText(/what Second Health Plan has agreed to pay/)).toBeVisible()
  await expect(page.getByRole('combobox', { name: 'Rate file' })).toContainText('second-plan.json')

  await searchFor(page, { code: '99213' })
  await expect(page).toHaveURL(/code=99213.*file=\d+/)
  await expect(page.getByRole('heading', { name: 'Gamma Health' })).toBeVisible()
  await page.getByRole('listitem').filter({ hasText: 'Gamma Health' }).getByRole('button').click()
  const panel = page.getByRole('complementary', { name: 'Why this matched' })
  await panel.getByText('Source files').click()
  await expect(panel).toContainText('second-plan.json')
  await page.keyboard.press('Escape')

  // A file cut off part way is refused with the reason, and the upload in use stays in use.
  await chooser.setInputFiles({
    name: 'cut-off.json',
    mimeType: 'application/json',
    buffer: Buffer.from(second.slice(0, second.length / 2)),
  })
  await expect(page.getByRole('alert')).toContainText('cut-off.json was not loaded')
  await expect(page).toHaveURL(/file=\d+/)

  page.once('dialog', (dialog) => void dialog.accept())
  await page.getByRole('button', { name: 'Remove this file' }).click()
  await expect(page).not.toHaveURL(/file=/)
  await expect(page.getByRole('combobox', { name: 'Rate file' })).toHaveCount(0)
  // Back on the file from the index, with the code kept.
  await expect(page.getByRole('heading', { name: 'Gamma Health' })).toBeVisible()
})

test('a CSV file is matched to its columns, loaded, and traced back to its rows', async ({
  page,
}) => {
  const csv = [
    'Billing Code,Code Type,Provider Name,TIN,NPI,Our Price,Billing Class',
    '99213,CPT,Aspen Family Medicine,55-2389815,1826705508,106.66,professional',
    '99213,CPT,Aspen Family Medicine,55-2389815,1185100589,106.66,professional',
    '99213,CPT,Birch Hospital,98-7654321,1730155086,240.00,institutional',
  ].join('\n')

  await page.getByLabel('Rate file to upload').setInputFiles({
    name: 'our-rates.csv',
    mimeType: 'text/csv',
    buffer: Buffer.from(csv),
  })

  // Recognisable headers are mapped already; "Our Price" is not, and loading waits for it.
  await expect(page.getByRole('heading', { name: 'Match the columns' })).toBeVisible()
  await expect(page.getByLabel('Billing code', { exact: true })).toHaveValue('Billing Code')
  await expect(page.getByLabel('Provider name', { exact: true })).toHaveValue('Provider Name')
  await expect(page.getByRole('button', { name: 'Load file' })).toBeDisabled()
  await page.getByLabel('Negotiated rate', { exact: true }).selectOption('Our Price')
  await page.getByRole('button', { name: 'Load file' }).click()

  await expect(page).toHaveURL(/file=\d+/)
  await searchFor(page, { code: '99213' })
  await expect(page.getByRole('heading', { name: 'Aspen Family Medicine' })).toBeVisible()
  await expect(page.getByRole('heading', { name: 'Birch Hospital' })).toBeVisible()

  await page
    .getByRole('listitem')
    .filter({ hasText: 'Aspen Family Medicine' })
    .getByRole('button')
    .click()
  const panel = page.getByRole('complementary', { name: 'Why this matched' })
  // Two rows that differ only in NPI are one rate, traced to both rows.
  await expect(panel).toContainText('rows 2 to 3')
  await expect(panel).toContainText('negotiated_rate ← Our Price')
  await page.keyboard.press('Escape')

  // The same headers again: the mapping confirmed above is now the default.
  await page.getByLabel('Rate file to upload').setInputFiles({
    name: 'next-month.csv',
    mimeType: 'text/csv',
    buffer: Buffer.from(csv.replace('106.66', '110.00').replace('106.66', '110.00')),
  })
  await expect(page.getByLabel('Negotiated rate', { exact: true })).toHaveValue('Our Price')
  await expect(page.getByText('Remembered').first()).toBeVisible()
  await page.getByRole('button', { name: 'Cancel' }).click()

  page.once('dialog', (dialog) => void dialog.accept())
  await page.getByRole('button', { name: 'Remove this file' }).click()
  await expect(page).not.toHaveURL(/file=/)
})
