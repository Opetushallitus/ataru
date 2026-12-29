import { test, expect, Browser, Page } from '@playwright/test'

import {
  getHakijanNakymanOsoite,
  getLomakkeenHaunOsoite,
  kirjauduVirkailijanNakymaan,
  lisaaLomake,
  poistaLomake,
} from '../playwright-ataru-utils'
import { unsafeFoldOption, waitForResponse } from '../playwright-utils'

const hakukohteet = [
  { oid: '1.2.246.562.20.00000000031', nimi: 'Testikoulutus A' },
  { oid: '1.2.246.562.20.00000000032', nimi: 'Testikoulutus B' },
]

// Luo lomakkeen ja avaa sen hakijana niin, että lomakkeen haku korvataan
// annetuilla tarjontatiedoilla. Hakukohteita on kaksi, koska ainoa hakukohde
// valittaisiin automaattisesti eikä hakukenttää silloin näytettäisi.
const avaaLomakeHaulla = async (
  browser: Browser,
  tarjonta: Record<string, unknown>
): Promise<{ page: Page; lomakkeenAvain: string }> => {
  const page = await browser.newPage()

  await Promise.all([
    waitForResponse(page, 'GET', (url) =>
      url.includes('/lomake-editori/api/forms')
    ),
    kirjauduVirkailijanNakymaan(page),
  ])

  const lomake = await lisaaLomake(page)
  const lomakkeenAvain = unsafeFoldOption(lomake.lomakkeenAvain)

  await page.route(
    new RegExp(`/hakemus/api/form/${lomakkeenAvain}\\?role=hakija`),
    async (route) => {
      const response = await route.fetch()
      const json = await response.json()
      const content = (json.content as Array<Record<string, unknown>>).map(
        (field) =>
          field.fieldType === 'hakukohteet'
            ? {
                ...field,
                options: hakukohteet.map(({ oid, nimi }) => ({
                  value: oid,
                  label: { fi: nimi },
                })),
              }
            : field
      )
      await route.fulfill({
        json: {
          ...json,
          tarjonta: {
            ...(json.tarjonta ?? {}),
            ...tarjonta,
            hakukohteet: hakukohteet.map(({ oid, nimi }) => ({
              oid,
              name: { fi: nimi },
              'tarjoaja-name': { fi: 'Testioppilaitos' },
              archived: false,
              'can-be-applied-to?': true,
              hakuaika: { on: true },
              'opetuskieli-koodi-urit': ['oppilaitoksenopetuskieli_1'],
              hakukohderyhmat: [],
            })),
          },
          content,
        },
      })
    }
  )

  await Promise.all([
    waitForResponse(page, 'GET', (url) =>
      url.includes(getLomakkeenHaunOsoite(lomakkeenAvain))
    ),
    page.goto(getHakijanNakymanOsoite(lomakkeenAvain)),
  ])

  return { page, lomakkeenAvain }
}

test.describe('korkeakouluhaun hakukohteiden hakukenttä', () => {
  test.describe.configure({ mode: 'serial' })

  let page: Page
  let lomakkeenAvain: string

  test.beforeAll(async ({ browser }) => {
    ;({ page, lomakkeenAvain } = await avaaLomakeHaulla(browser, {
      'prioritize-hakukohteet': false,
    }))
  })

  test.afterAll(async ({ request }) => {
    if (lomakkeenAvain) {
      await poistaLomake(request, lomakkeenAvain)
    }
    await page.close()
  })

  test('hakukentällä on näkyvä nimilappu, joka pysyy kirjoitettaessa', async () => {
    await page.locator('.application__hakukohde-selection-open-search').click()

    const nimilappu = page.locator('label', {
      hasText: 'Etsi tämän haun koulutuksia',
    })
    const hakukentta = page.getByLabel('Etsi tämän haun koulutuksia')

    await expect(nimilappu).toBeVisible()
    await expect(hakukentta).toBeVisible()
    await expect(hakukentta).not.toHaveAttribute('placeholder')

    await hakukentta.fill('Testikoulutus')
    await expect(nimilappu).toBeVisible()
    await expect(
      page.locator('.application__search-hit-hakukohde-row')
    ).toHaveCount(2)
  })
})

test.describe('toisen asteen yhteishaun hakukohteiden hakukenttä', () => {
  test.describe.configure({ mode: 'serial' })

  let page: Page
  let lomakkeenAvain: string

  test.beforeAll(async ({ browser }) => {
    // Toisen asteen yhteishaussa hakukohteet valitaan toisen asteen
    // hakukohdekomponentilla.
    ;({ page, lomakkeenAvain } = await avaaLomakeHaulla(browser, {
      yhteishaku: true,
      'kohdejoukko-uri': 'haunkohdejoukko_11#1',
      'prioritize-hakukohteet': true,
    }))
  })

  test.afterAll(async ({ request }) => {
    if (lomakkeenAvain) {
      await poistaLomake(request, lomakkeenAvain)
    }
    await page.close()
  })

  test('hakukentällä on näkyvä nimilappu, joka pysyy kirjoitettaessa', async () => {
    const nimilappu = page.locator('label', {
      hasText: 'Etsi oppilaitosta tai koulutusta',
    })
    const hakukentta = page.getByLabel('Etsi oppilaitosta tai koulutusta')

    await expect(nimilappu).toBeVisible()
    await expect(hakukentta).toBeVisible()
    await expect(hakukentta).not.toHaveAttribute('placeholder')

    await hakukentta.fill('Testikoulutus')
    await expect(nimilappu).toBeVisible()
    await expect(
      page.locator('.application__search-hit-hakukohde-row-2nd')
    ).toHaveCount(2)
  })

  test('nimilapun klikkaus siirtää fokuksen hakukenttään', async () => {
    await page
      .locator('label', { hasText: 'Etsi oppilaitosta tai koulutusta' })
      .click()
    await expect(
      page.getByLabel('Etsi oppilaitosta tai koulutusta')
    ).toBeFocused()
  })
})
