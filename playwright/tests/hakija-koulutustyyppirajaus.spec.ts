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

let page: Page
let lomakkeenAvain: string

// Haussa on oltava useampi hakukohde, koska ainoa hakukohde valitaan
// automaattisesti eikä hakukohteen valintaa ja rajausta silloin näytetä.
const hakukohteet = [
  { oid: '1.2.246.562.20.00000000021', nimi: 'Testikoulutus A' },
  { oid: '1.2.246.562.20.00000000022', nimi: 'Testikoulutus B' },
]

const koulutustyypit = [
  {
    uri: 'koulutustyyppi_26',
    value: '26',
    label: { fi: 'Ammatillinen perustutkinto' },
  },
  {
    uri: 'koulutustyyppi_2',
    value: '2',
    label: { fi: 'Lukiokoulutus' },
  },
]

const rajausPainike = () =>
  page.getByRole('button', { name: 'Rajaa koulutustyypillä' })
const rajausPaneeli = () =>
  page.getByRole('group', { name: 'Rajaa koulutustyypillä' })
const suljePainike = () =>
  rajausPaneeli().getByRole('button', { name: 'Sulje' })

test.beforeAll(async ({ browser }) => {
  page = await browser.newPage()

  await Promise.all([
    waitForResponse(page, 'GET', (url) =>
      url.includes('/lomake-editori/api/forms')
    ),
    kirjauduVirkailijanNakymaan(page),
  ])

  const lomake = await lisaaLomake(page)
  lomakkeenAvain = unsafeFoldOption(lomake.lomakkeenAvain)

  await page.route('**/hakemus/api/koulutustyypit', (route) =>
    route.fulfill({ json: koulutustyypit })
  )

  // Lomakkeen haku korvataan toisen asteen yhteishaulla, jotta hakukohteet
  // valitaan toisen asteen hakukohdekomponentilla, jossa koulutustyyppirajaus on.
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
            yhteishaku: true,
            'kohdejoukko-uri': 'haunkohdejoukko_11#1',
            'prioritize-hakukohteet': true,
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
})

test.afterAll(async ({ request }) => {
  if (lomakkeenAvain) {
    await poistaLomake(request, lomakkeenAvain)
  }
  await page.close()
})

test('rajauspainike kertoo, onko koulutustyyppipaneeli suljettu', async () => {
  await expect(rajausPainike()).toHaveAttribute('aria-expanded', 'false')
  await expect(rajausPaneeli()).toHaveCount(0)
})

test('avattu paneeli on painikkeen ohjaama ryhmä ja painike kertoo sen olevan auki', async () => {
  await rajausPainike().click()

  await expect(rajausPainike()).toHaveAttribute('aria-expanded', 'true')
  await expect(rajausPaneeli()).toBeVisible()
  const paneelinId = await rajausPaneeli().getAttribute('id')
  await expect(rajausPainike()).toHaveAttribute(
    'aria-controls',
    paneelinId ?? ''
  )
  await expect(
    rajausPaneeli().getByRole('checkbox', { name: 'Lukiokoulutus' })
  ).toBeVisible()
})

test('paneelin sulkeminen Sulje-painikkeella palauttaa fokuksen rajauspainikkeeseen', async () => {
  await suljePainike().press('Enter')

  await expect(rajausPaneeli()).toHaveCount(0)
  await expect(rajausPainike()).toHaveAttribute('aria-expanded', 'false')
  await expect(rajausPainike()).toBeFocused()
})

test('paneelin voi sulkea Esc-näppäimellä, jolloin fokus palaa rajauspainikkeeseen', async () => {
  await rajausPainike().press('Enter')
  await expect(rajausPaneeli()).toBeVisible()

  await rajausPaneeli().getByRole('checkbox', { name: 'Lukiokoulutus' }).focus()
  await page.keyboard.press('Escape')

  await expect(rajausPaneeli()).toHaveCount(0)
  await expect(rajausPainike()).toHaveAttribute('aria-expanded', 'false')
  await expect(rajausPainike()).toBeFocused()
})
