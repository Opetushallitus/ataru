import { test, expect, Page } from '@playwright/test'
import {
  getHakijanNakymanOsoite,
  kirjauduVirkailijanNakymaan,
  luoLomakeAvaimella,
  poistaLomake,
} from '../playwright-ataru-utils'

test.describe.configure({ mode: 'serial' })

let page: Page

const monikielinenLomake = 'kieliversiot-fi-sv-en'
const ruotsinkielinenLomake = 'kieliversiot-sv'

const metadata = {
  'created-by': { name: 'system', oid: 'system', date: '1970-01-01T00:00:00Z' },
  'modified-by': {
    name: 'system',
    oid: 'system',
    date: '1970-01-01T00:00:00Z',
  },
}

const sisalto = [
  {
    fieldClass: 'formField',
    fieldType: 'textField',
    id: 'kieliversiot-kysymys',
    label: { fi: 'Kysymys', sv: 'Fråga', en: 'Question' },
    metadata,
    params: {},
    validators: [],
  },
]

const kielilinkki = (nimi: string) =>
  page.locator('.application__header-text').getByRole('link', { name: nimi })

test.beforeAll(async ({ browser }) => {
  page = await browser.newPage()
  await kirjauduVirkailijanNakymaan(page)
  await luoLomakeAvaimella(
    page,
    monikielinenLomake,
    sisalto,
    'Kieliversiolomake',
    ['fi', 'sv', 'en']
  )
  await luoLomakeAvaimella(
    page,
    ruotsinkielinenLomake,
    sisalto,
    'Svensk blankett',
    ['sv']
  )
})

test.afterAll(async () => {
  await poistaLomake(page.request, monikielinenLomake)
  await poistaLomake(page.request, ruotsinkielinenLomake)
  await page.close()
})

test('kieliversioiden linkeillä on linkkitekstin ja kohdesivun kielimääritys', async () => {
  await page.goto(getHakijanNakymanOsoite(monikielinenLomake))

  await expect(kielilinkki('På svenska')).toHaveAttribute('lang', 'sv')
  await expect(kielilinkki('På svenska')).toHaveAttribute('hreflang', 'sv')
  await expect(kielilinkki('In English')).toHaveAttribute('lang', 'en')
  await expect(kielilinkki('In English')).toHaveAttribute('hreflang', 'en')
  await expect(page.locator('html')).toHaveAttribute('lang', 'fi')
})

test('ruotsinkielisellä sivulla suomenkielisen version linkillä on suomen kielimääritys', async () => {
  await page.goto(`${getHakijanNakymanOsoite(monikielinenLomake)}?lang=sv`)

  await expect(kielilinkki('Suomeksi')).toHaveAttribute('lang', 'fi')
  await expect(kielilinkki('Suomeksi')).toHaveAttribute('hreflang', 'fi')
  await expect(page.locator('html')).toHaveAttribute('lang', 'sv')
})

test('sivun kieli vastaa lomakkeen kieltä, kun lomake on vain ruotsiksi', async () => {
  await page.goto(getHakijanNakymanOsoite(ruotsinkielinenLomake))

  await expect(page.getByTestId('application-header-label')).toHaveText(
    'Svensk blankett'
  )
  await expect(page.locator('html')).toHaveAttribute('lang', 'sv')
})

test('sivun kieli vastaa lomakkeen kieltä, kun pyydettyä kieltä ei ole lomakkeella', async () => {
  await page.goto(`${getHakijanNakymanOsoite(ruotsinkielinenLomake)}?lang=en`)

  await expect(page.getByTestId('application-header-label')).toHaveText(
    'Svensk blankett'
  )
  await expect(page.locator('html')).toHaveAttribute('lang', 'sv')
})
