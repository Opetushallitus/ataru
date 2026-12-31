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

const DIALOGIN_TEKSTI =
  'Koska olet suorittanut tutkinnon, et voi hakea tässä haussa.'

const OTSIKOLLISEN_DIALOGIN_TEKSTI = 'Lue tämä ennen kuin jatkat.'

const valintakysymys = (
  metadata: unknown,
  id: string,
  kysymys: string,
  [kylla, ei]: [string, string],
  infoteksti: { otsikko: string; teksti: string }
) => ({
  metadata,
  fieldClass: 'formField',
  fieldType: 'singleChoice',
  id,
  label: { fi: kysymys },
  params: {},
  validators: [],
  options: [
    {
      value: '0',
      label: { fi: kylla },
      followups: [
        {
          metadata,
          fieldClass: 'modalInfoElement',
          fieldType: 'p',
          id: `${id}-ilmoitus`,
          label: { fi: infoteksti.otsikko },
          text: { fi: infoteksti.teksti },
          'button-text': { fi: 'Sulje' },
          params: {},
        },
      ],
    },
    { value: '1', label: { fi: ei } },
  ],
})

// Ensimmäisen kysymyksen myönteinen vastaus avaa koko ruudun infotekstin
// samoin kuin toisen asteen perusopetusmoduulin tutkintokysymys, ja otsikko
// on tyhjä kuten moduulissa. Toisen kysymyksen infotekstillä on otsikko.
const tutkintokysymysosio = (metadata: unknown) => ({
  metadata,
  fieldClass: 'wrapperElement',
  fieldType: 'fieldset',
  id: 'tutkintokysymysosio',
  label: { fi: 'Tutkinnot' },
  params: {},
  children: [
    valintakysymys(
      metadata,
      'tutkintokysymys',
      'Oletko suorittanut tutkinnon?',
      ['Olen suorittanut', 'En ole suorittanut'],
      { otsikko: '', teksti: DIALOGIN_TEKSTI }
    ),
    valintakysymys(
      metadata,
      'huomiokysymys',
      'Haluatko lisätietoa?',
      ['Haluan lisätietoa', 'En halua lisätietoa'],
      { otsikko: 'Huomio', teksti: OTSIKOLLISEN_DIALOGIN_TEKSTI }
    ),
  ],
})

const tekstikentta = (
  metadata: unknown,
  id: string,
  kysymys: string,
  ehto: { 'comparison-operator': string; 'answer-compared-to': number } | null,
  teksti: string
) => ({
  metadata,
  fieldClass: 'formField',
  fieldType: 'textField',
  id,
  label: { fi: kysymys },
  params: {},
  validators: [],
  options: [
    {
      value: '0',
      label: { fi: '' },
      ...(ehto ? { condition: { ...ehto, 'data-type': 'int' } } : {}),
      followups: [
        {
          metadata,
          fieldClass: 'modalInfoElement',
          fieldType: 'p',
          id: `${id}-ilmoitus`,
          label: { fi: '' },
          text: { fi: teksti },
          'button-text': { fi: 'Sulje' },
          params: {},
        },
      ],
    },
  ],
})

const IAN_TEKSTI = 'Alle 15-vuotias ei voi hakea tässä haussa.'
const LISATIETOJEN_TEKSTI = 'Lisätiedot näkyvät virkailijalle.'

// Tekstikentän vastaus avaa infotekstin ehdolla (ikä alle 15) tai ilman
// ehtoa heti, kun kentässä on tekstiä.
const tekstikenttaosio = (metadata: unknown) => ({
  metadata,
  fieldClass: 'wrapperElement',
  fieldType: 'fieldset',
  id: 'tekstikenttaosio',
  label: { fi: 'Tekstikentät' },
  params: {},
  children: [
    tekstikentta(
      metadata,
      'ika',
      'Ikä',
      { 'comparison-operator': '<', 'answer-compared-to': 15 },
      IAN_TEKSTI
    ),
    tekstikentta(
      metadata,
      'lisatiedot',
      'Lisätiedot',
      null,
      LISATIETOJEN_TEKSTI
    ),
  ],
})

const VALIKON_TEKSTI = 'Huoltajan suostumus tarvitaan ennen hakemista.'

// Pudotusvalikon ensimmäinen vaihtoehto avaa koko ruudun infotekstin.
const valikkoosio = (metadata: unknown) => ({
  metadata,
  fieldClass: 'wrapperElement',
  fieldType: 'fieldset',
  id: 'valikkoosio',
  label: { fi: 'Pudotusvalikot' },
  params: {},
  children: [
    {
      metadata,
      fieldClass: 'formField',
      fieldType: 'dropdown',
      id: 'huoltaja',
      label: { fi: 'Oletko alaikäinen?' },
      params: {},
      validators: [],
      options: [
        {
          value: '0',
          label: { fi: 'Olen alaikäinen' },
          followups: [
            {
              metadata,
              fieldClass: 'modalInfoElement',
              fieldType: 'p',
              id: 'huoltaja-ilmoitus',
              label: { fi: '' },
              text: { fi: VALIKON_TEKSTI },
              'button-text': { fi: 'Sulje' },
              params: {},
            },
          ],
        },
        { value: '1', label: { fi: 'En ole alaikäinen' } },
      ],
    },
  ],
})

let page: Page

const dialogi = () => page.getByRole('alertdialog')
const suljePainike = () => dialogi().getByRole('button', { name: 'Sulje' })
const kylla = () => page.getByRole('radio', { name: 'Olen suorittanut' })
const ei = () => page.getByRole('radio', { name: 'En ole suorittanut' })

// Odottaa, että re-frame on käsitellyt tapahtumat ja reagent renderöinyt.
const odotaRenderointi = () =>
  page.evaluate(
    () =>
      new Promise((resolve) =>
        requestAnimationFrame(() => requestAnimationFrame(resolve))
      )
  )

// Valinta tehdään näppäimistöllä, jotta fokus on valintanapissa samoin kuin
// raportin tilanteessa.
const valitseNappaimistolla = async (
  valintanappi: ReturnType<typeof kylla>
) => {
  await valintanappi.focus()
  await page.keyboard.press('Space')
}

test.beforeAll(async ({ browser }) => {
  page = await browser.newPage()
  await kirjauduVirkailijanNakymaan(page)
  const sisalto = (await haeOletuslomakkeenSisalto(page)) as Array<{
    metadata: unknown
  }>
  await luoLomakeAvaimella(page, lomakkeenAvain, [
    ...sisalto,
    tutkintokysymysosio(sisalto[0].metadata),
    tekstikenttaosio(sisalto[0].metadata),
    valikkoosio(sisalto[0].metadata),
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

test('valinta avaa modaalisen dialogin, jonka nimenä on sen teksti', async () => {
  await expect(dialogi()).toHaveCount(0)

  await valitseNappaimistolla(kylla())

  await expect(dialogi()).toBeVisible()
  await expect(dialogi()).toHaveAttribute('aria-modal', 'true')
  await expect(dialogi()).toHaveAccessibleName(DIALOGIN_TEKSTI)
  // Tyhjää otsikkoa ei renderöidä.
  await expect(dialogi().getByRole('heading')).toHaveCount(0)
})

test('fokus siirtyy dialogin painikkeeseen ja pysyy dialogissa', async () => {
  await expect(suljePainike()).toBeFocused()

  await page.keyboard.press('Tab')
  await expect(suljePainike()).toBeFocused()

  await page.keyboard.press('Shift+Tab')
  await expect(suljePainike()).toBeFocused()
})

test('fokus palaa dialogin takaa, jos se on päätynyt sen ulkopuolelle', async () => {
  // Esimerkiksi hiirellä taustaa klikattaessa fokus putoaa sivun runkoon.
  await page.evaluate(() => (document.activeElement as HTMLElement).blur())
  await page.keyboard.press('Tab')
  await expect(suljePainike()).toBeFocused()
})

test('Sulje-painike sulkee dialogin ja palauttaa fokuksen valintanappiin', async () => {
  await page.keyboard.press('Enter')

  await expect(dialogi()).toHaveCount(0)
  await expect(kylla()).toBeFocused()
  await expect(kylla()).toBeChecked()
})

test('Esc sulkee dialogin ja palauttaa fokuksen valintanappiin', async () => {
  await valitseNappaimistolla(ei())
  await expect(ei()).toBeChecked()
  await valitseNappaimistolla(kylla())
  await expect(kylla()).toBeChecked()
  await expect(suljePainike()).toBeFocused()

  await page.keyboard.press('Escape')

  await expect(dialogi()).toHaveCount(0)
  await expect(kylla()).toBeFocused()
})

test('jos fokus ei ollut valintanapissa, se siirretään sulkiessa valittuun vaihtoehtoon', async () => {
  // Safari ei kohdista valintanappia klikattaessa. Tilanne jäljitellään
  // valitsemalla vaihtoehto ohjelmallisesti fokuksen ollessa sivun rungossa.
  await valitseNappaimistolla(ei())
  await expect(ei()).toBeChecked()
  await ei().evaluate((el) => el.blur())
  await kylla().evaluate((el) => (el as HTMLInputElement).click())
  await expect(suljePainike()).toBeFocused()

  await suljePainike().press('Enter')

  await expect(dialogi()).toHaveCount(0)
  await expect(kylla()).toBeFocused()
})

test('otsikollisen dialogin nimenä on otsikko ja kuvauksena teksti', async () => {
  // Lomake näyttää vain ensimmäisen näkyvän koko ruudun infotekstin, joten
  // edellisen kysymyksen infoteksti piilotetaan vaihtamalla vastaus.
  await valitseNappaimistolla(ei())
  await expect(ei()).toBeChecked()

  await valitseNappaimistolla(
    page.getByRole('radio', { name: 'Haluan lisätietoa' })
  )

  await expect(dialogi()).toHaveAccessibleName('Huomio')
  await expect(dialogi()).toHaveAccessibleDescription(
    OTSIKOLLISEN_DIALOGIN_TEKSTI
  )
  await expect(dialogi().getByRole('heading', { name: 'Huomio' })).toBeVisible()
  await expect(suljePainike()).toBeFocused()

  await page.keyboard.press('Escape')
  await expect(dialogi()).toHaveCount(0)
})

test.describe('tekstikentän vastauksen avaama infoteksti', () => {
  const ika = () => page.getByRole('textbox', { name: 'Ikä' })
  const lisatiedot = () => page.getByRole('textbox', { name: 'Lisätiedot' })

  test.beforeAll(async () => {
    // Lomake näyttää vain ensimmäisen näkyvän koko ruudun infotekstin, joten
    // edellisten kysymysten infotekstit piilotetaan vaihtamalla vastaukset.
    const eiLisatietoa = page.getByRole('radio', {
      name: 'En halua lisätietoa',
    })
    await valitseNappaimistolla(eiLisatietoa)
    await expect(eiLisatietoa).toBeChecked()
    await expect(ei()).toBeChecked()
    await expect(dialogi()).toHaveCount(0)
  })

  test('kirjoittaminen jatkuu, vaikka ensimmäinen merkki täyttää ehdon', async () => {
    await ika().focus()
    // Merkkien välissä on tavallisen kirjoitusnopeuden mukainen tauko, jotta
    // ensimmäinen merkki ehtii renderöityä ennen toista.
    await page.keyboard.type('17', { delay: 150 })

    await expect(ika()).toHaveValue('17')
    await expect(ika()).toBeFocused()
    await expect(dialogi()).toHaveCount(0)
  })

  test('dialogi näkyy kirjoitettaessa, ja fokus siirtyy siihen kentästä poistuttaessa', async () => {
    await ika().fill('')
    await ika().focus()
    await page.keyboard.type('5')

    await expect(dialogi()).toHaveAccessibleName(IAN_TEKSTI)
    await expect(ika()).toBeFocused()
    await expect(ika()).toHaveValue('5')

    await page.keyboard.press('Tab')

    await expect(suljePainike()).toBeFocused()
    await expect(ika()).toHaveValue('5')
  })

  test('suljettaessa fokus palaa kenttään ja arvo säilyy', async () => {
    await page.keyboard.press('Enter')

    await expect(dialogi()).toHaveCount(0)
    await expect(ika()).toBeFocused()
    await expect(ika()).toHaveValue('5')
  })

  test('arvon muuttaminen ei palauta vanhaa arvoa', async () => {
    await ika().fill('20')
    await odotaRenderointi()
    await ika().press('Backspace')

    await expect(ika()).toHaveValue('2')
    await expect(dialogi()).toBeVisible()
    await page.keyboard.press('Escape')
    await expect(dialogi()).toHaveCount(0)
    await expect(ika()).toHaveValue('2')

    await ika().fill('30')
    // Odotetaan renderöinti (re-frame ja reagent), ennen kuin seuraava testi
    // siirtää fokuksen pois kentästä. Muuten kentän blur tallentaisi
    // edellisen renderöinnin arvon, kuten kaikissa hakijan tekstikentissä.
    await odotaRenderointi()
  })

  test('ehdottoman infotekstin avaava kenttä säilyttää kirjoitetun tekstin', async () => {
    await lisatiedot().focus()
    await page.keyboard.type('Hei', { delay: 150 })

    await expect(lisatiedot()).toHaveValue('Hei')
    await expect(lisatiedot()).toBeFocused()
    await expect(dialogi()).toHaveAccessibleName(LISATIETOJEN_TEKSTI)

    await page.keyboard.press('Tab')
    await expect(suljePainike()).toBeFocused()
    await page.keyboard.press('Escape')

    await expect(lisatiedot()).toBeFocused()
    await expect(lisatiedot()).toHaveValue('Hei')
  })
})

test.describe('pudotusvalikon vastauksen avaama infoteksti', () => {
  const valikko = () =>
    page.getByRole('combobox', { name: 'Oletko alaikäinen?' })

  test.beforeAll(async () => {
    // Lomake näyttää vain ensimmäisen näkyvän koko ruudun infotekstin, joten
    // edellisen osion infoteksti piilotetaan tyhjentämällä kenttä.
    const lisatiedot = page.getByRole('textbox', { name: 'Lisätiedot' })
    await lisatiedot.fill('')
    // Ennen kentästä poistumista odotetaan renderöinti, jotta blur ei
    // tallenna edellistä arvoa.
    await odotaRenderointi()
    await lisatiedot.blur()
    await expect(lisatiedot).toHaveValue('')
    await expect(dialogi()).toHaveCount(0)
  })

  test('näppäimistöllä valittaessa fokus siirtyy dialogiin ja Enter sulkee sen', async () => {
    await valikko().focus()
    await page.keyboard.press('ArrowDown')
    await page.keyboard.press('Enter')

    await expect(dialogi()).toHaveAccessibleName(VALIKON_TEKSTI)
    await expect(suljePainike()).toBeFocused()
    await expect(valikko()).toHaveValue('Olen alaikäinen')

    await page.keyboard.press('Enter')

    await expect(dialogi()).toHaveCount(0)
    await expect(valikko()).toBeFocused()
    await expect(valikko()).toHaveValue('Olen alaikäinen')
  })
})
