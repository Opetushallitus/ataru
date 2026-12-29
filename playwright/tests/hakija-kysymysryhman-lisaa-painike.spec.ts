import { randomUUID } from 'crypto'
import { test, expect, Page } from '@playwright/test'

import {
  getHakijanNakymanOsoite,
  getLomakkeenHaunOsoite,
  haeOletuslomakkeenSisalto,
  kirjauduVirkailijanNakymaan,
  luoLomakeAvaimella,
  poistaLomake,
} from '../playwright-ataru-utils'
import { waitForResponse } from '../playwright-utils'

test.describe.configure({ mode: 'serial' })

const lomakkeenAvain = randomUUID()

const tekstikentta = (metadata: unknown, id: string, nimi: string) => ({
  metadata,
  fieldClass: 'formField',
  fieldType: 'textField',
  id,
  label: { fi: nimi },
  params: {},
  validators: [],
})

const kysymysryhma = (
  metadata: unknown,
  id: string,
  otsikko: string,
  kentta: unknown
) => ({
  metadata,
  fieldClass: 'questionGroup',
  fieldType: 'fieldset',
  id,
  label: { fi: otsikko },
  params: {},
  children: [kentta],
})

// Henkilötietomoduulin kansalaisuusryhmän lisäksi lomakkeella on yksi
// otsikollinen ja yksi otsikoton kysymysryhmä.
const kysymysryhmaosio = (metadata: unknown) => ({
  metadata,
  fieldClass: 'wrapperElement',
  fieldType: 'fieldset',
  id: 'kysymysryhmaosio',
  label: { fi: 'Lisätiedot' },
  params: {},
  children: [
    kysymysryhma(
      metadata,
      'kielitaito-ryhma',
      'Kielitaito',
      tekstikentta(metadata, 'kielitaito-kieli', 'Kieli')
    ),
    kysymysryhma(
      metadata,
      'harrastus-ryhma',
      '',
      tekstikentta(metadata, 'harrastus-nimi', 'Harrastus')
    ),
  ],
})

let page: Page

test.beforeAll(async ({ browser }) => {
  page = await browser.newPage()
  await kirjauduVirkailijanNakymaan(page)
  const sisalto = (await haeOletuslomakkeenSisalto(page)) as Array<{
    metadata: unknown
  }>
  await luoLomakeAvaimella(page, lomakkeenAvain, [
    ...sisalto,
    kysymysryhmaosio(sisalto[0].metadata),
  ])
  await Promise.all([
    waitForResponse(page, 'GET', (url) =>
      url.includes(getLomakkeenHaunOsoite(lomakkeenAvain))
    ),
    page.goto(getHakijanNakymanOsoite(lomakkeenAvain)),
  ])
})

test.afterAll(async ({ request }) => {
  await poistaLomake(request, lomakkeenAvain)
  await page.close()
})

test('kansalaisuuden lisäyspainikkeen nimi kertoo, mitä lisätään', async () => {
  const painike = page.getByRole('button', {
    name: 'Lisää kansalaisuus',
    exact: true,
  })
  await expect(painike).toBeVisible()
  await expect(painike).toHaveText('Lisää kansalaisuus')

  const kansalaisuudet = page.getByRole('combobox', { name: /Kansalaisuus/ })
  await expect(kansalaisuudet).toHaveCount(1)
  await painike.click()
  await expect(kansalaisuudet).toHaveCount(2)
})

test('otsikollisen kysymysryhmän lisäyspainikkeen nimessä on ryhmän otsikko', async () => {
  const painike = page.getByRole('button', {
    name: 'Lisää: Kielitaito',
    exact: true,
  })
  await expect(painike).toBeVisible()
  await expect(painike).toHaveText('Lisää')

  const kentat = page.getByRole('textbox', { name: 'Kieli', exact: true })
  await expect(kentat).toHaveCount(1)
  await painike.click()
  await expect(kentat).toHaveCount(2)
})

test('otsikottoman kysymysryhmän lisäyspainikkeen nimi on Lisää', async () => {
  const ryhma = page
    .locator('.application__question-group')
    .filter({ has: page.getByRole('textbox', { name: 'Harrastus' }) })
  const painike = ryhma.getByRole('button', { name: 'Lisää', exact: true })
  await expect(painike).toBeVisible()
  await expect(painike).not.toHaveAttribute('aria-label')
})
