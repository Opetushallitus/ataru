import { test, expect, Page } from '@playwright/test'

import {
  getHakijanNakymanOsoite,
  getLomakkeenHaunOsoite,
  kirjauduVirkailijanNakymaan,
  lisaaLomake,
  poistaLomake,
} from '../playwright-ataru-utils'
import { unsafeFoldOption, waitForResponse } from '../playwright-utils'

test.describe.configure({ mode: 'serial' })

// Extracts each rgb()/rgba() color from a computed `box-shadow` value, in
// declaration order. The application's `.accessible-focus-ring()` LESS mixin
// (see resources/less/vars.less) always emits exactly two layers: a light
// halo immediately around the element, then a darker ring outside it. This
// guarantees the ring is visible against a fixed, known color instead of the
// element's own (possibly similarly-colored) background.
const parseBoxShadowColors = (boxShadow: string): string[] =>
  boxShadow.match(/rgba?\([^)]+\)/g) ?? []

const relativeLuminance = ([r, g, b]: number[]): number => {
  const toLinear = (channel: number) => {
    const s = channel / 255
    return s <= 0.03928 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4)
  }
  const [rl, gl, bl] = [r, g, b].map(toLinear)
  return 0.2126 * rl + 0.7152 * gl + 0.0722 * bl
}

const toRgbTuple = (rgb: string): number[] =>
  (rgb.match(/[\d.]+/g) ?? []).slice(0, 3).map(Number)

// WCAG contrast ratio, per https://www.w3.org/TR/WCAG21/#dfn-contrast-ratio
const contrastRatio = (colorA: string, colorB: string): number => {
  const lA = relativeLuminance(toRgbTuple(colorA))
  const lB = relativeLuminance(toRgbTuple(colorB))
  const [lighter, darker] = lA > lB ? [lA, lB] : [lB, lA]
  return (lighter + 0.05) / (darker + 0.05)
}

let page: Page
let lomakkeenTunnisteet: { lomakkeenAvain: string; lomakkeenId: number }

const TEST_HAKUKOHDE_OID_1 = '1.2.246.562.20.00000000001'
const TEST_HAKUKOHDE_OID_2 = '1.2.246.562.20.00000000002'
const TEST_PRIORISOIVA_HAKUKOHDE_RYHMA_OID = '1.2.246.562.28.00000000001'

const testTarjontaHakukohteet = [
  {
    oid: TEST_HAKUKOHDE_OID_1,
    archived: false,
    'can-be-applied-to?': true,
    hakuaika: { on: true },
    koulutukset: [{ oid: '1.2.246.562.17.00000000001' }],
    'opetuskieli-koodi-urit': ['oppilaitoksenopetuskieli_1'],
    hakukohderyhmat: [TEST_PRIORISOIVA_HAKUKOHDE_RYHMA_OID],
  },
  {
    oid: TEST_HAKUKOHDE_OID_2,
    archived: false,
    'can-be-applied-to?': true,
    hakuaika: { on: true },
    'opetuskieli-koodi-urit': ['oppilaitoksenopetuskieli_1'],
    hakukohderyhmat: [TEST_PRIORISOIVA_HAKUKOHDE_RYHMA_OID],
  },
]

const testHakukohdeOptions = [
  {
    value: TEST_HAKUKOHDE_OID_1,
    label: { fi: 'Testikoulutus A' },
    description: { fi: 'Testikoulutus A kuvaus' },
  },
  {
    value: TEST_HAKUKOHDE_OID_2,
    label: { fi: 'Testikoulutus B' },
    description: { fi: 'Testikoulutus B kuvaus' },
  },
]

const openSearch = async () => {
  await page.locator('.application__hakukohde-selection-open-search').click()
  await expect(
    page.locator('.application__hakukohde-selection-search-container')
  ).toBeVisible()
}

const ensureSearchClosed = async () => {
  const container = page.locator(
    '.application__hakukohde-selection-search-container'
  )
  if (await container.isVisible()) {
    await page.keyboard.press('Escape')
    await expect(container).toBeHidden()
  }
}

const fillSearchAndWaitForResults = async (
  query: string,
  expectedCount: number
) => {
  const input = page.locator('.application__form-text-input-in-box')
  await input.fill(query)
  await expect(
    page.locator('.application__search-hit-hakukohde-row')
  ).toHaveCount(expectedCount)
}

const ensureTwoHakukohteetSelected = async () => {
  const selectedRows = page.locator('.application__selected-hakukohde-row')
  let selectedRowCount = await selectedRows.count()

  if (selectedRowCount === 0) {
    await page
      .locator('.application__search-hit-hakukohde-row--select-button')
      .first()
      .click()
    selectedRowCount = 1
  }

  if (selectedRowCount === 1) {
    await page
      .locator('.application__search-hit-hakukohde-row--select-button')
      .first()
      .click()
  }

  await expect(selectedRows).toHaveCount(2)
}

test.beforeAll(async ({ browser }) => {
  page = await browser.newPage()

  await Promise.all([
    waitForResponse(page, 'GET', (url) =>
      url.includes('/lomake-editori/api/forms')
    ),
    kirjauduVirkailijanNakymaan(page),
  ])

  const lomake = await lisaaLomake(page)
  lomakkeenTunnisteet = {
    lomakkeenAvain: unsafeFoldOption(lomake.lomakkeenAvain),
    lomakkeenId: unsafeFoldOption(lomake.lomakkeenId),
  }

  // Intercept form fetch and inject test hakukohteet into both tarjonta data
  // and the hakukohteet field options so search returns results
  const formApiPattern = new RegExp(
    `/hakemus/api/form/${lomakkeenTunnisteet.lomakkeenAvain}\\?role=hakija`
  )
  await page.route(formApiPattern, async (route) => {
    const response = await route.fetch()
    const json = await response.json()

    type FormField = {
      fieldType?: string
      options?: unknown
      [key: string]: unknown
    }

    const contentWithOptions = (json.content as FormField[]).map((field) => {
      if (field.fieldType === 'hakukohteet') {
        return { ...field, options: testHakukohdeOptions }
      }
      return field
    })

    await route.fulfill({
      json: {
        ...json,
        tarjonta: {
          ...(json.tarjonta ?? {}),
          hakukohteet: testTarjontaHakukohteet,
          // Needed so the priority-increase/decrease controls render once
          // more than one hakukohde is selected (see :application/prioritize-hakukohteet?)
          'prioritize-hakukohteet': true,
        },
        'priorisoivat-hakukohderyhmat': [
          {
            'haku-oid': '1.2.246.562.29.00000000000000000001',
            'hakukohderyhma-oid': TEST_PRIORISOIVA_HAKUKOHDE_RYHMA_OID,
            prioriteetit: [[TEST_HAKUKOHDE_OID_2], [TEST_HAKUKOHDE_OID_1]],
          },
        ],
        content: contentWithOptions,
      },
    })
  })

  await Promise.all([
    waitForResponse(page, 'GET', (url) =>
      url.includes(getLomakkeenHaunOsoite(lomakkeenTunnisteet.lomakkeenAvain))
    ),
    page.goto(getHakijanNakymanOsoite(lomakkeenTunnisteet.lomakkeenAvain)),
  ])

  // Buttons animate their box-shadow/background-color on :hover/:focus
  // (see button-mixin in resources/less/button-component.less). Zeroing the
  // transition duration makes computed-style reads of those properties
  // deterministic instead of racing the animation.
  await page.addStyleTag({
    content:
      '* { transition-duration: 0s !important; transition-delay: 0s !important; }',
  })
})

test.afterAll(async ({ request }) => {
  await poistaLomake(request, lomakkeenTunnisteet.lomakkeenAvain)
  await page.close()
})

test('Hakukohde search input is a plain search field controlling the results', async () => {
  await openSearch()

  const input = page.locator('.application__form-text-input-in-box')
  await expect(input).not.toHaveAttribute('role')
  await expect(input).not.toHaveAttribute('aria-haspopup')
  await expect(input).toHaveAttribute(
    'aria-controls',
    'hakukohde-search-results'
  )
})

test('Hakukohde search results are a list labelled by a visible label', async () => {
  const results = page.locator(
    '.application__hakukohde-selection-search-results'
  )
  await expect(results).toHaveAttribute('id', 'hakukohde-search-results')
  await expect(results).not.toHaveAttribute('role')
  await expect(
    results.getByRole('list', { name: 'Hakutulokset' })
  ).toBeVisible()

  const label = page.locator('#hakukohde-search-results-label')
  await expect(label).toBeVisible()
  await expect(label).toHaveText('Hakutulokset')
})

test('No-results message has role=status when search returns no hits', async () => {
  const input = page.locator('.application__form-text-input-in-box')
  await input.fill('zzzzzzzzz')

  const noHits = page.locator(
    '.application__hakukohde-selection-search-no-hits'
  )
  await expect(noHits).toBeVisible()
  await expect(noHits).toHaveAttribute('role', 'status')

  // Restore blank query for subsequent tests
  await input.fill('')
})

test('Hakukohde search result rows are list items without listbox option semantics, and Lisää has boolean aria-disabled', async () => {
  await fillSearchAndWaitForResults('Te', 2)

  const results = page.locator(
    '.application__hakukohde-selection-search-results'
  )
  await expect(results.getByRole('listitem')).toHaveCount(2)
  await expect(page.getByRole('listbox')).toHaveCount(0)
  await expect(page.getByRole('option')).toHaveCount(0)

  const firstRow = page
    .locator('.application__search-hit-hakukohde-row')
    .first()
  await expect(firstRow).not.toHaveAttribute('tabindex')

  const addButton = page
    .locator('.application__search-hit-hakukohde-row--select-button')
    .first()
  const ariaDisabled = await addButton.getAttribute('aria-disabled')
  expect(ariaDisabled).toMatch(/^(true|false)$/)
})

test('ArrowDown from search input moves focus to first result', async () => {
  // Search input already has 'Te' from previous test with 2 results visible
  const input = page.locator('.application__form-text-input-in-box')
  await input.click()
  await input.press('ArrowDown')

  await expect(
    page
      .locator('.application__search-hit-hakukohde-row--select-button')
      .first()
  ).toBeFocused()
})

test('ArrowDown/Up keyboard navigation moves between result rows and back to input', async () => {
  // Focus is on first result Lisää button from previous test
  const firstButton = page
    .locator('.application__search-hit-hakukohde-row--select-button')
    .first()
  const secondButton = page
    .locator('.application__search-hit-hakukohde-row--select-button')
    .nth(1)
  const input = page.locator('.application__form-text-input-in-box')

  await page.keyboard.press('ArrowDown')
  await expect(secondButton).toBeFocused()

  await page.keyboard.press('ArrowUp')
  await expect(firstButton).toBeFocused()

  await page.keyboard.press('ArrowUp')
  await expect(input).toBeFocused()
})

test('Escape key closes search panel and returns focus to open-search button', async () => {
  // Input is focused from previous test
  await page.keyboard.press('Escape')

  await expect(
    page.locator('.application__hakukohde-selection-search-container')
  ).toBeHidden()
  await expect(
    page.locator('.application__hakukohde-selection-open-search')
  ).toBeFocused()
})

test('Tyhjennä palauttaa fokuksen hakukenttään', async () => {
  await openSearch()

  const input = page.locator('.application__form-text-input-in-box')

  for (const key of ['Enter', 'Space']) {
    await input.fill('oikeusnotaari')

    const clearButton = page.getByRole('button', { name: 'Tyhjennä' })
    await clearButton.focus()
    await clearButton.press(key)

    await expect(input).toHaveValue('')
    await expect(input).toBeFocused()
    await expect(clearButton).toHaveCount(0)
  }

  await ensureSearchClosed()
})

test("Clicking Lisää moves focus to the selected row's Lue lisää link; the row announces the selection with hidden text; checkmark icon has aria-hidden=true", async () => {
  await openSearch()
  await fillSearchAndWaitForResults('Te', 2)

  // Click Lisää on first result
  await page
    .locator('.application__search-hit-hakukohde-row--select-button')
    .first()
    .click()

  // The selected row has no button, so focus moves to its Lue lisää link
  // instead of the row itself
  const selectedRow = page.locator(
    '.application__search-hit-hakukohde-row--selected'
  )
  await expect(selectedRow).toHaveCount(1)
  await expect(selectedRow).not.toHaveAttribute('tabindex')
  await expect(
    selectedRow.getByRole('link', { name: /^Lue lisää: Testikoulutus A/ })
  ).toBeFocused()

  // Checkmark icon is hidden from assistive technologies; the selection is
  // announced with visually hidden text instead
  const checkIcon = selectedRow.locator(
    '.application__search-hit-hakukohde-row--selected-check'
  )
  await expect(checkIcon).toHaveAttribute('aria-hidden', 'true')
  await expect(selectedRow.locator('.visually-hidden')).toHaveText(
    'Hakukohde lisätty: Testikoulutus A'
  )
})

test('Arrow navigation reaches selected hakukohde rows via their Lue lisää link', async () => {
  // First hakukohde is selected from previous test. Navigation targets are
  // the selected row's Lue lisää link and the second row's Lisää button.
  const input = page.locator('.application__form-text-input-in-box')
  await input.click()
  await input.press('ArrowDown')

  await expect(
    page
      .locator('.application__search-hit-hakukohde-row--selected')
      .getByRole('link', { name: /^Lue lisää/ })
  ).toBeFocused()

  // ArrowDown from the selected row reaches the only remaining Lisää button (first hakukohde is selected, so its button is replaced by a checkmark; .first() points to the second hakukohde's button)
  await page.keyboard.press('ArrowDown')
  await expect(
    page
      .locator('.application__search-hit-hakukohde-row--select-button')
      .first()
  ).toBeFocused()

  await ensureSearchClosed()
})

test('Focus ring on the hovered/active "Lisää" button meets the WCAG 1.4.11 non-text contrast minimum', async () => {
  // Reproduces the reported bug: the button's hover/active background
  // (@primary-green-700) sits right next to the focus ring, which used to be
  // a fixed dark green (@primary-green-900) - only ~1.95:1 contrast.
  await openSearch()
  const addButton = page
    .locator('.application__search-hit-hakukohde-row--select-button')
    .first()
  await expect(addButton).toBeVisible()

  await addButton.hover()
  await addButton.focus()
  await expect(addButton).toBeFocused()

  const boxShadow = await addButton.evaluate(
    (el) => getComputedStyle(el).boxShadow
  )
  const [haloColor, ringColor] = parseBoxShadowColors(boxShadow)
  expect(
    haloColor && ringColor,
    `expected a two-layer halo+ring box-shadow, got: "${boxShadow}"`
  ).toBeTruthy()
  expect(
    contrastRatio(haloColor, ringColor),
    `focus ring ${ringColor} against halo ${haloColor} is below the WCAG 1.4.11 3:1 minimum`
  ).toBeGreaterThanOrEqual(3)

  await ensureSearchClosed()
})

test('Focus ring on the always-green priority-decrease button meets the WCAG 1.4.11 non-text contrast minimum', async () => {
  // This control is drawn entirely out of @primary-green-700 borders (a
  // triangle), so its focus ring is adjacent to that green at all times, not
  // just on hover - the clearest case of the reported bug.

  // Select the second hakukohde too: with only one hakukohde selected, both
  // priority-increase and priority-decrease are disabled (and unfocusable).
  await openSearch()
  await ensureTwoHakukohteetSelected()
  await ensureSearchClosed()

  const decreaseButton = page
    .locator(
      '.application__selected-hakukohde-row--priority-decrease:not(.disabled)'
    )
    .first()
  await decreaseButton.focus()
  await expect(decreaseButton).toBeFocused()

  const boxShadow = await decreaseButton.evaluate(
    (el) => getComputedStyle(el).boxShadow
  )
  const [haloColor, ringColor] = parseBoxShadowColors(boxShadow)
  expect(
    haloColor && ringColor,
    `expected a two-layer halo+ring box-shadow, got: "${boxShadow}"`
  ).toBeTruthy()
  expect(
    contrastRatio(haloColor, ringColor),
    `focus ring ${ringColor} against halo ${haloColor} is below the WCAG 1.4.11 3:1 minimum`
  ).toBeGreaterThanOrEqual(3)
})

test('Focus ring on the attachment-remove confirm button meets the WCAG 1.4.11 non-text contrast minimum', async () => {
  // application__form-attachment-remove-button__confirm carries both this
  // class and .application__form-attachment-remove-button at once (see
  // src/cljs/ataru/hakija/components/attachment.cljs:88,109 - the "Vahvista
  // poisto"/"Vahvista latauksen peruutus" button). Both classes have an
  // equal-specificity `:focus` rule in hakija.less; previously the __confirm
  // one was declared later and overrode the accessible-focus-ring mixin with
  // a flat box-shadow matching its own hover background - reintroducing the
  // bug in red. The real button only appears after uploading a file and
  // clicking "Poista" once, so this instead exercises the exact class/rule
  // pairing directly against the page's already-loaded, real stylesheet.
  const boxShadow = await page.evaluate(() => {
    const button = document.createElement('button')
    button.className =
      'application__form-attachment-remove-button application__form-attachment-remove-button__confirm'
    document.body.appendChild(button)
    button.focus()
    const boxShadow = getComputedStyle(button).boxShadow
    button.remove()
    return boxShadow
  })

  const [haloColor, ringColor] = parseBoxShadowColors(boxShadow)
  expect(
    haloColor && ringColor,
    `expected a two-layer halo+ring box-shadow, got: "${boxShadow}"`
  ).toBeTruthy()
  expect(
    contrastRatio(haloColor, ringColor),
    `focus ring ${ringColor} against halo ${haloColor} is below the WCAG 1.4.11 3:1 minimum`
  ).toBeGreaterThanOrEqual(3)
})

test('Priorization warning is announced from active priority controls', async () => {
  // An earlier test may already have selected both hakukohteet, in which case
  // the form is full and the open-search button is no longer rendered.
  const selectedRows = page.locator('.application__selected-hakukohde-row')
  if ((await selectedRows.count()) < 2) {
    await openSearch()
    await fillSearchAndWaitForResults('Te', 2)
    await ensureTwoHakukohteetSelected()
  }

  const firstSelectedRow = selectedRows.nth(0)
  const secondSelectedRow = selectedRows.nth(1)

  const firstWarningId = `hakukohde-priorization-warning-${TEST_HAKUKOHDE_OID_1}`
  const secondWarningId = `hakukohde-priorization-warning-${TEST_HAKUKOHDE_OID_2}`

  for (const [row, warningId] of [
    [firstSelectedRow, firstWarningId],
    [secondSelectedRow, secondWarningId],
  ] as const) {
    const warning = row.locator(
      '.application__selected-hakukohde-row--offending-priorization'
    )

    await expect(warning).toHaveAttribute('id', warningId)
    await expect(warning).toHaveAttribute('role', 'alert')
    await expect(warning).toHaveAttribute('aria-live', 'polite')
    await expect(warning.locator('.zmdi-alert-circle')).toHaveAttribute(
      'aria-hidden',
      'true'
    )
    await expect(warning).toContainText(
      'Hakukohteet ovat väärässä ensisijaisuusjärjestyksessä'
    )
    await expect(warning).toContainText('Testikoulutus B')
    await expect(warning).toContainText(
      'tulee olla korkeammalla prioriteetillä kuin'
    )
    await expect(warning).toContainText('Testikoulutus A')
  }

  await expect(
    firstSelectedRow.locator(
      '.application__selected-hakukohde-row--priority-decrease'
    )
  ).toHaveAttribute('aria-describedby', firstWarningId)
  await expect(
    secondSelectedRow.locator(
      '.application__selected-hakukohde-row--priority-increase'
    )
  ).toHaveAttribute('aria-describedby', secondWarningId)

  await ensureSearchClosed()
})
