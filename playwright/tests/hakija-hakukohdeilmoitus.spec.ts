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

const HAKUKOHDE_OID_A = '1.2.246.562.20.00000000011'
const HAKUKOHDE_OID_B = '1.2.246.562.20.00000000012'

const tarjontaHakukohde = (oid: string, nimi: string) => ({
  oid,
  name: { fi: nimi },
  'tarjoaja-name': { fi: 'Testioppilaitos' },
  archived: false,
  'can-be-applied-to?': true,
  hakuaika: { on: true },
  'opetuskieli-koodi-urit': ['oppilaitoksenopetuskieli_1'],
  hakukohderyhmat: [],
})

const hakukohdeOptions = [
  { value: HAKUKOHDE_OID_A, label: { fi: 'Testikoulutus A' } },
  { value: HAKUKOHDE_OID_B, label: { fi: 'Testikoulutus B' } },
]

const ilmoitus = () => page.locator('.application__toast-message')
const tilaAlue = () =>
  page.locator('.application__hakukohde-2nd-contents-wrapper [role="status"]')

// Hakukenttä näytetään vain valitsemattomalla rivillä, joten uusin rivi on
// aina viimeinen hakukenttä.
const valitseHakukohde = async (nimi: string) => {
  const hakukentta = page.locator('.application__form-text-input-in-box').last()
  await hakukentta.fill('Testikoulutus')
  await page
    .locator('.application__search-hit-hakukohde-row-2nd', { hasText: nimi })
    .click()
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
  lomakkeenAvain = unsafeFoldOption(lomake.lomakkeenAvain)

  // Lomakkeen haku korvataan toisen asteen yhteishaulla, jotta hakukohteet
  // valitaan toisen asteen hakukohdekomponentilla.
  await page.route(
    new RegExp(`/hakemus/api/form/${lomakkeenAvain}\\?role=hakija`),
    async (route) => {
      const response = await route.fetch()
      const json = await response.json()
      const content = (json.content as Array<Record<string, unknown>>).map(
        (field) =>
          field.fieldType === 'hakukohteet'
            ? { ...field, options: hakukohdeOptions }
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
            hakukohteet: [
              tarjontaHakukohde(HAKUKOHDE_OID_A, 'Testikoulutus A'),
              tarjontaHakukohde(HAKUKOHDE_OID_B, 'Testikoulutus B'),
            ],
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

test('hakukohteen lisäämisen ilmoitus ei katoa itsestään', async () => {
  await expect(tilaAlue()).toBeEmpty()

  await valitseHakukohde('Testikoulutus A')

  await expect(ilmoitus()).toHaveText('Hakukohde lisätty: Testikoulutus A')
  await expect(tilaAlue()).toHaveText('Hakukohde lisätty: Testikoulutus A')

  // Aiemmin ilmoitus piilotettiin 3,5 sekunnin kuluttua. Odotetaan oikeaa
  // aikaa, koska kellon ohjaus vaikuttaisi myös hakukentän viiveeseen.
  // eslint-disable-next-line playwright/no-wait-for-timeout
  await page.waitForTimeout(4500)
  await expect(ilmoitus()).toBeVisible()
})

test('uusi ilmoitus korvaa edellisen, eivätkä ilmoitukset kasaudu', async () => {
  await page.getByRole('button', { name: 'Lisää hakukohde' }).click()
  await valitseHakukohde('Testikoulutus B')

  await expect(ilmoitus()).toHaveCount(1)
  await expect(ilmoitus()).toHaveText('Hakukohde lisätty: Testikoulutus B')

  await page
    .getByRole('button', {
      name: 'Siirrä hakukohteen mieluisuusjärjestystä eteenpäin',
    })
    .click()

  await expect(ilmoitus()).toHaveCount(1)
  await expect(ilmoitus()).toHaveText(/siirretty ylös$/)
  await expect(tilaAlue()).toHaveText(/siirretty ylös$/)
})

test('Sulje ilmoitus -painikkeeseen pääsee sarkaimella hakukohdeosion jälkeen', async () => {
  // Ilmoitus näkyy alalaidassa, mutta sarkainjärjestyksessä se on heti
  // hakukohdeosion viimeisen painikkeen jälkeen ennen seuraavaa osiota.
  // Molemmat hakukohteet on valittu, joten osion viimeinen painike on
  // alimman rivin Poista.
  await page
    .locator('#valitut-hakukohteet')
    .getByRole('button', { name: 'Poista' })
    .last()
    .focus()
  await page.keyboard.press('Tab')
  await expect(
    page.getByRole('button', { name: 'Sulje ilmoitus' })
  ).toBeFocused()
})

test('ilmoituksen voi sulkea Sulje ilmoitus -painikkeella', async () => {
  await page.getByRole('button', { name: 'Sulje ilmoitus' }).press('Enter')

  await expect(ilmoitus()).toHaveCount(0)
  await expect(tilaAlue()).toBeEmpty()
  await expect(page.locator('#valitut-hakukohteet')).toBeFocused()
})

test('hakukohteen poistamisesta näytetään ilmoitus', async () => {
  await page.getByRole('button', { name: 'Poista' }).first().click()

  await expect(ilmoitus()).toHaveCount(1)
  await expect(ilmoitus()).toHaveText('Hakukohde poistettu')
  await expect(tilaAlue()).toHaveText('Hakukohde poistettu')
})
