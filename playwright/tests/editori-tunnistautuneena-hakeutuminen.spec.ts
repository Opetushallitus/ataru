import { test, expect, Page } from '@playwright/test'
import { unsafeFoldOption } from '../playwright-utils'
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

const mockaaHakuaikaAlkanut = async (page: Page, hakuaikaAlkanut: boolean) =>
  await page.route(
    `**/lomake-editori/api/forms/${lomakkeenAvain}/hakuaika-alkanut`,
    async (route) => {
      await route.fulfill({ json: { 'hakuaika-alkanut': hakuaikaAlkanut } })
    }
  )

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

    await toggle.click()
    await expect(toggle).toBeChecked()
  })

  test('Lomakkeen muokkaaja ei voi muuttaa asetusta, kun hakuaika on alkanut', async () => {
    await mockaaHakuaikaAlkanut(page, true)
    await avaaLomake(page)

    await expect(haeHakuaikaAlkanutSelite(page)).toBeVisible()
    const toggle = haeTunnistautuminenToggle(page)
    await expect(toggle).toBeDisabled()

    await page.unroute(
      `**/lomake-editori/api/forms/${lomakkeenAvain}/hakuaika-alkanut`
    )
  })

  test('Rekisterinpitäjä voi muuttaa asetusta, vaikka hakuaika on alkanut', async ({
    browser,
  }) => {
    const superuserPage = await browser.newPage()
    await kirjauduVirkailijanNakymaan(superuserPage, 'SUPERUSER')
    await mockaaHakuaikaAlkanut(superuserPage, true)
    await avaaLomake(superuserPage)

    await expect(haeHakuaikaAlkanutSelite(superuserPage)).toBeVisible()
    await expect(haeTunnistautuminenToggle(superuserPage)).toBeEnabled()

    await superuserPage.close()
  })
})
