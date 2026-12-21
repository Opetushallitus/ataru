import { test, expect, Page } from '@playwright/test'
import { unsafeFoldOption, waitForResponse } from '../playwright-utils'
import {
  kirjauduVirkailijanNakymaan,
  lisaaLomake,
  poistaLomake,
} from '../playwright-ataru-utils'

test.describe.configure({ mode: 'serial' })

let lomakkeenAvain: string
let page: Page

const haeTunnistautuminenToggle = (page: Page) =>
  page.getByTestId('toggle-allow-hakeminen-tunnistautuneena')

const haeHakuaikaAlkanutSelite = (page: Page) =>
  page.getByTestId('allow-hakeminen-tunnistautuneena-hakuaika-alkanut')

const haeHakuaikaVirheSelite = (page: Page) =>
  page.getByTestId('allow-hakeminen-tunnistautuneena-hakuaika-virhe')

const hakuaikaAlkanutOsoite = () =>
  `**/lomake-editori/api/forms/${lomakkeenAvain}/hakuaika-alkanut`

const mockaaHakuaikaAlkanut = async (page: Page, hakuaikaAlkanut: boolean) =>
  await page.route(hakuaikaAlkanutOsoite(), async (route) => {
    await route.fulfill({ json: { 'hakuaika-alkanut': hakuaikaAlkanut } })
  })

const avaaLomake = async (page: Page) =>
  await page.goto(`/lomake-editori/editor/${lomakkeenAvain}`)

test.beforeAll(async ({ browser }) => {
  page = await browser.newPage()

  await kirjauduVirkailijanNakymaan(page)

  const lomake = await lisaaLomake(page)

  lomakkeenAvain = unsafeFoldOption(lomake.lomakkeenAvain)
})

test.afterAll(async ({ request }) => {
  await poistaLomake(request, lomakkeenAvain)
  await page.close()
})

test.describe('Lomakkeella voi hakea tunnistautuneena -asetus', () => {
  test('Lomakkeen muokkaaja voi ottaa asetuksen käyttöön, kun hakuaika ei ole alkanut', async () => {
    await avaaLomake(page)

    const toggle = haeTunnistautuminenToggle(page)
    await expect(toggle).toBeEnabled()
    await expect(toggle).not.toBeChecked()
    await expect(haeHakuaikaAlkanutSelite(page)).toBeHidden()

    // Asetus muuttuu vasta, kun hakuajan tila on tarkistettu uudelleen.
    await Promise.all([
      waitForResponse(page, 'GET', (url) =>
        url.includes(
          `/lomake-editori/api/forms/${lomakkeenAvain}/hakuaika-alkanut`
        )
      ),
      toggle.click(),
    ])
    await expect(toggle).toBeChecked()
    // Editori tallentaa tyhjän lomakkeen muutokset vain lomakkeen nimen muuttuessa, joten asetus
    // tallennetaan nimen muutoksen yhteydessä. Tallennuspyynnössä on oltava asetuksen muutos.
    await Promise.all([
      page.waitForRequest(
        (request) =>
          request.method() === 'PUT' &&
          request.url().includes('/lomake-editori/api/forms/') &&
          (request.postData() ?? '').includes(
            'allow-hakeminen-tunnistautuneena'
          )
      ),
      page
        .getByTestId('form-name-input')
        .fill('Tunnistautuneena hakeutumisen testilomake 2'),
    ])

    // Muutos on tallentunut, kun lomake avataan uudelleen.
    await avaaLomake(page)
    await expect(toggle).toBeChecked()
  })

  test('Asetus ei muutu, jos hakuaika on alkanut lomakkeen ollessa auki', async () => {
    await avaaLomake(page)
    const toggle = haeTunnistautuminenToggle(page)
    await expect(toggle).toBeEnabled()
    await expect(toggle).toBeChecked()

    await mockaaHakuaikaAlkanut(page, true)
    try {
      await toggle.click()
      await expect(haeHakuaikaAlkanutSelite(page)).toBeVisible()
      await expect(toggle).toBeDisabled()
      await expect(toggle).toBeChecked()
    } finally {
      await page.unroute(hakuaikaAlkanutOsoite())
    }
  })

  test('Lomakkeen muokkaaja ei voi muuttaa asetusta, kun hakuaika on alkanut', async () => {
    await mockaaHakuaikaAlkanut(page, true)
    try {
      await avaaLomake(page)

      await expect(haeHakuaikaAlkanutSelite(page)).toBeVisible()
      await expect(haeTunnistautuminenToggle(page)).toBeDisabled()
    } finally {
      await page.unroute(hakuaikaAlkanutOsoite())
    }
  })

  test('Asetusta ei voi muuttaa, jos hakuajan tilaa ei saada', async () => {
    await page.route(hakuaikaAlkanutOsoite(), async (route) => {
      await route.fulfill({ status: 500, json: {} })
    })
    try {
      await avaaLomake(page)

      await expect(haeHakuaikaVirheSelite(page)).toBeVisible()
      await expect(haeTunnistautuminenToggle(page)).toBeDisabled()
    } finally {
      await page.unroute(hakuaikaAlkanutOsoite())
    }
  })

  test('Rekisterinpitäjä voi muuttaa asetusta, vaikka hakuaika on alkanut', async ({
    browser,
  }) => {
    const superuserPage = await browser.newPage()
    try {
      await kirjauduVirkailijanNakymaan(superuserPage, 'SUPERUSER')
      await mockaaHakuaikaAlkanut(superuserPage, true)
      await avaaLomake(superuserPage)

      await expect(haeHakuaikaAlkanutSelite(superuserPage)).toBeVisible()
      await expect(haeTunnistautuminenToggle(superuserPage)).toBeEnabled()
    } finally {
      await superuserPage.close()
    }
  })
})
