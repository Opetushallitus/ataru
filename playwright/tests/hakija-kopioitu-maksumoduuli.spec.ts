import { expect, Page, test } from '@playwright/test'
import {
  getHakemuksenLahettamisenOsoite,
  getHakijanNakymanOsoite,
  getLomakkeenMuuttamisenOsoite,
  kirjauduVirkailijanNakymaan,
  lisaaLomake,
  poistaLomake,
  taytaHenkilotietomoduuli,
} from '../playwright-ataru-utils'
import {
  selectOption,
  unsafeFoldOption,
  waitForResponse,
} from '../playwright-utils'

type FormNode = {
  id: string
  module?: string
  children?: FormNode[]
  'koodisto-source'?: Record<string, unknown>
  'section-visibility-conditions'?: unknown[]
}

const MAKSUMODUULIN_ID = 'kk-application-payment-wrapper'

const haeLomakkeenSisalto = async (
  page: Page,
  lomakkeenId: number
): Promise<FormNode[]> => {
  const response = await page.request.get(
    `/lomake-editori/api/forms/${lomakkeenId}`
  )
  expect(response.ok()).toBeTruthy()
  return ((await response.json()) as { content: FormNode[] }).content
}

const vaadiArvo = <T>(arvo: T | null, viesti: string): T => {
  if (arvo === null) {
    throw new Error(viesti)
  }
  return arvo
}

const etsiKentta = (nodes: FormNode[], id: string): FormNode | undefined => {
  for (const node of nodes) {
    if (node.id === id) {
      return node
    }
    const found = etsiKentta(node.children ?? [], id)
    if (found) {
      return found
    }
  }
  return undefined
}

test.describe('Lomakkeelle kopioitu hakemusmaksumoduuli', () => {
  let page: Page
  let lahdelomakkeenAvain: string | null = null
  let lomakkeenAvain: string | null = null
  let lomakkeenId: number | null = null

  test.beforeAll(async ({ browser }) => {
    test.setTimeout(120000)
    page = await browser.newPage()
    await kirjauduVirkailijanNakymaan(page)

    // Lähdelomakkeelle maksumoduuli lisätään samalla tavalla kuin
    // hakemusmaksullisen haun lomakkeelle. Lisäys vaatii pääkäyttäjän.
    const lahdelomake = await lisaaLomake(page)
    lahdelomakkeenAvain = unsafeFoldOption(lahdelomake.lomakkeenAvain)
    const lahdelomakkeenId = unsafeFoldOption(lahdelomake.lomakkeenId)
    const superuserPage = await browser.newPage()
    await kirjauduVirkailijanNakymaan(superuserPage, 'SUPERUSER')
    const moduulinLisays = await superuserPage.request.put(
      `/lomake-editori/api/forms/${lahdelomakkeenAvain}/upsert-kk-application-payment-module`
    )
    expect(moduulinLisays.ok()).toBeTruthy()
    await superuserPage.close()
    const maksumoduuli = etsiKentta(
      await haeLomakkeenSisalto(page, lahdelomakkeenId),
      MAKSUMODUULIN_ID
    )
    expect(maksumoduuli).toBeDefined()

    // Maksumoduuli kopioidaan henkilötieto-osion perään samalla
    // muutosoperaatiolla, jonka editori lähettää kopioitaessa.
    const lomake = await lisaaLomake(page)
    lomakkeenAvain = unsafeFoldOption(lomake.lomakkeenAvain)
    lomakkeenId = unsafeFoldOption(lomake.lomakkeenId)
    const sisalto = await haeLomakkeenSisalto(page, lomakkeenId)
    const henkilotietojenIndeksi = sisalto.findIndex(
      (node) => node.module === 'person-info'
    )
    expect(henkilotietojenIndeksi).toBeGreaterThanOrEqual(0)
    const kopiointi = await page.request.put(
      getLomakkeenMuuttamisenOsoite(lomakkeenId),
      {
        data: [
          {
            type: 'create-move-group',
            groups: [
              {
                'sibling-above': sisalto[henkilotietojenIndeksi].id,
                'sibling-below':
                  sisalto[henkilotietojenIndeksi + 1]?.id ?? null,
                elements: [maksumoduuli],
              },
            ],
          },
        ],
      }
    )
    expect(kopiointi.ok()).toBeTruthy()
  })

  test.afterAll(async ({ request }) => {
    if (lomakkeenAvain) {
      await poistaLomake(request, lomakkeenAvain)
    }
    if (lahdelomakkeenAvain) {
      await poistaLomake(request, lahdelomakkeenAvain)
    }
    await page.close()
  })

  test('tallennus lisää kansalaisuuskenttään maksumoduulin piilottavat säännöt', async () => {
    const sisalto = await haeLomakkeenSisalto(
      page,
      vaadiArvo(lomakkeenId, 'Lomakkeen tunniste puuttuu')
    )
    const henkilotiedot = sisalto.find((node) => node.module === 'person-info')
    // Henkilötietomoduuli säilyy ennallaan, jotta editorin tallennukset
    // osuvat edelleen samaan osioon
    expect(henkilotiedot?.id).toBe('onr')
    const kansalaisuus = etsiKentta(sisalto, 'nationality')
    expect(kansalaisuus?.['section-visibility-conditions']).toEqual([
      {
        'section-name': MAKSUMODUULIN_ID,
        condition: {
          'comparison-operator': '=',
          'data-type': 'str',
          'answer-compared-to': '246',
        },
      },
      {
        'section-name': MAKSUMODUULIN_ID,
        condition: {
          'comparison-operator': '=',
          'data-type': 'str',
          'answer-compared-to': '248',
        },
      },
    ])
    expect(kansalaisuus?.['koodisto-source']).not.toHaveProperty(
      'default-option'
    )
  })

  test('maksumoduuli piilotetaan Suomen ja Ahvenanmaan kansalaisilta', async () => {
    await page.goto(
      getHakijanNakymanOsoite(
        vaadiArvo(lomakkeenAvain, 'Lomakkeen avain puuttuu')
      )
    )

    const kansalaisuus = page
      .getByRole('combobox', { name: /Kansalaisuus/i })
      .first()
    const maksumoduulinOtsikko = page.getByRole('heading', {
      name: 'Hakemusmaksu ja lukuvuosimaksu',
    })

    // Kansalaisuutta ei ole valittu valmiiksi
    await expect(kansalaisuus).toHaveValue('')
    await expect(maksumoduulinOtsikko).toBeVisible()

    await selectOption(page, kansalaisuus, { label: 'Suomi' })
    await expect(maksumoduulinOtsikko).toBeHidden()

    await selectOption(page, kansalaisuus, { label: 'Ruotsi' })
    await expect(maksumoduulinOtsikko).toBeVisible()

    await selectOption(page, kansalaisuus, { label: 'Ahvenanmaa' })
    await expect(maksumoduulinOtsikko).toBeHidden()
  })

  test('Suomen kansalainen voi lähettää hakemuksen vastaamatta maksumoduuliin', async () => {
    await page.goto(
      getHakijanNakymanOsoite(
        vaadiArvo(lomakkeenAvain, 'Lomakkeen avain puuttuu')
      )
    )
    const sahkoposti = `kopioitu-maksumoduuli-${Date.now()}@example.com`
    await taytaHenkilotietomoduuli(page, {
      'first-name': 'Kaija',
      'last-name': 'Kansalainen',
      ssn: '160600A999C',
      email: sahkoposti,
      'verify-email': sahkoposti,
      phone: '0401234567',
      address: 'Testikatu 1',
      'postal-code': '00100',
      'home-town': 'Helsinki',
    })
    await selectOption(
      page,
      page.getByRole('combobox', { name: /Kansalaisuus/i }).first(),
      { label: 'Suomi' }
    )
    await expect(
      page.getByRole('heading', { name: 'Hakemusmaksu ja lukuvuosimaksu' })
    ).toBeHidden()

    const [lahetys] = await Promise.all([
      waitForResponse(page, 'POST', (url) =>
        url.includes(getHakemuksenLahettamisenOsoite())
      ),
      page.getByTestId('send-application-button').click(),
    ])
    expect(lahetys.ok()).toBeTruthy()
    await expect(
      page.locator('.application__sent-placeholder-text')
    ).toBeVisible()
  })
})
