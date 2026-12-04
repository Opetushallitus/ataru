import { expect, Page, test } from '@playwright/test'
import {
  fillField,
  unsafeFoldOption,
  waitForResponse,
} from '../playwright-utils'
import {
  getApplicationIdFromSubmitResponse,
  getApplicationSecretById,
  getHakemuksenLahettamisenOsoite,
  getHakijanNakymanOsoite,
  getLomakkeenHaunOsoite,
  kirjauduVirkailijanNakymaan,
  lisaaLomake,
  poistaLomake,
  taytaHenkilotietomoduuli,
} from '../playwright-ataru-utils'

test.describe.configure({ mode: 'serial' })

// Virkailijan istunnon siirto hakemuspalveluun on lipun :virkailija-session-edit takana. Testit ajetaan
// vain ympäristössä, jossa lippu on päällä; muuten virkailija käyttää salaisuuslinkkiä.
const virkailijaSessionEditEnabled = async (page: Page): Promise<boolean> => {
  const response = await page.request.get('/hakemus/')
  return /"virkailija-session-edit":\s*true/.test(await response.text())
}

const getSubmitButton = (page: Page) =>
  page.getByTestId('send-application-button')

test.describe('Virkailijan hakemuksen muokkaus istunnolla', () => {
  let page: Page
  let lomakkeenAvain: string | null = null
  let hakemuksenAvain: string | null = null

  test.beforeAll(async ({ browser }) => {
    page = await browser.newPage()
    test.skip(
      !(await virkailijaSessionEditEnabled(page)),
      'Virkailijan istunnon siirto ei ole käytössä'
    )

    await kirjauduVirkailijanNakymaan(page)
    const lomake = await lisaaLomake(page)
    lomakkeenAvain = unsafeFoldOption(lomake.lomakkeenAvain)
    const formKey = lomakkeenAvain

    await Promise.all([
      waitForResponse(page, 'GET', (url) =>
        url.includes(getLomakkeenHaunOsoite(formKey))
      ),
      page.goto(getHakijanNakymanOsoite(formKey)),
    ])
    await taytaHenkilotietomoduuli(page, {
      'first-name': 'Etunimi',
      'last-name': 'Sukunimi',
      ssn: '020202A0202',
      email: 'virkailija-istunto@example.com',
      'verify-email': 'virkailija-istunto@example.com',
      phone: '0401234567',
      address: 'Katutie 12 B',
      'postal-code': '40100',
      'home-town': '179',
    })
    const [submitResponse] = await Promise.all([
      waitForResponse(page, 'POST', (url) =>
        url.includes(getHakemuksenLahettamisenOsoite())
      ),
      getSubmitButton(page).click(),
    ])
    const applicationId =
      await getApplicationIdFromSubmitResponse(submitResponse)
    const secret = await getApplicationSecretById(page, applicationId)
    const application = (await (
      await page.request.get(`/hakemus/api/application?secret=${secret}`)
    ).json()) as { application: { key: string } }
    hakemuksenAvain = application.application.key
  })

  test.afterAll(async ({ request }) => {
    if (lomakkeenAvain) {
      await poistaLomake(request, lomakkeenAvain)
    }
    await page.close()
  })

  test('avaa hakemuksen muokattavaksi istunnolla ja tallentaa muutoksen', async () => {
    await page.goto(
      `/lomake-editori/api/applications/${hakemuksenAvain}/modify`
    )
    await expect(page).toHaveURL(
      new RegExp(`/hakemus/virkailija/application/${hakemuksenAvain}$`)
    )
    await expect(page.getByTestId('phone-input')).toHaveValue('0401234567')

    await fillField(page, page.getByTestId('phone-input'), '0407654321')
    await page.getByTestId('phone-input').press('Tab')
    const [editResponse] = await Promise.all([
      waitForResponse(page, 'PUT', (url) =>
        url.includes('/hakemus/api/virkailija/application')
      ),
      getSubmitButton(page).click(),
    ])
    expect(editResponse.ok()).toBeTruthy()
  })

  test('siirtotunniste ei kelpaa toisessa selaimessa', async ({ browser }) => {
    // Siirron vaiheet otetaan askel kerrallaan, jotta tunnisteen voi yrittää lunastaa toisessa selaimessa.
    const start = await page.request.get(
      `/lomake-editori/api/applications/${hakemuksenAvain}/modify`,
      { maxRedirects: 0 }
    )
    const bindingStep = await page.request.get(
      start.headers()['location'] ?? '',
      { maxRedirects: 0 }
    )
    const handoffStep = await page.request.get(
      bindingStep.headers()['location'] ?? '',
      { maxRedirects: 0 }
    )
    const exchangeUrl = handoffStep.headers()['location'] ?? ''
    expect(exchangeUrl).toContain('/hakemus/auth/virkailija?token=')

    const otherBrowser = await browser.newContext()
    const stolen = await otherBrowser.request.get(exchangeUrl, {
      maxRedirects: 0,
    })
    expect(stolen.status()).toBe(403)
    await otherBrowser.close()
  })

  test('avaa testihakemuksen täytettäväksi istunnolla', async () => {
    await page.goto(
      `/lomake-editori/api/preview/form/${lomakkeenAvain}?lang=fi`
    )
    await expect(page).toHaveURL(
      new RegExp(`/hakemus/virkailija/form/${lomakkeenAvain}`)
    )
    await expect(
      page.getByText('Testihakemus / Virkailijatäyttö')
    ).toBeVisible()
  })
})
