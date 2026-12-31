import { Browser, expect, Locator, Page, Request, test } from '@playwright/test'
import {
  fillField,
  getDropdownOptionValue,
  selectOption,
  unsafeFoldOption,
  waitForResponse,
} from '../playwright-utils'
import {
  asetaTestiHaku,
  asetaTestiHakukohde,
  getApplicationIdFromSubmitResponse,
  getApplicationSecretById,
  getHakemuksenLahettamisenOsoite,
  getHakijanNakymanOsoite,
  getLomakkeenHaunOsoite,
  kirjauduVirkailijanNakymaan,
  lisaaLomake,
  luoTestiHaunOid,
  poistaLomake,
  poistaTestiHaku,
  poistaTestiHakukohde,
  taytaHenkilotietomoduuli,
  teeJaOdotaLomakkeenTallennusta,
} from '../playwright-ataru-utils'

test.describe.configure({ mode: 'serial' })

type FormNode = {
  id?: string
  fieldType?: string
  module?: string
  [key: string]: unknown
}

const systemMetadata = {
  'created-by': {
    name: 'system',
    oid: 'system',
    date: '1970-01-01T00:00:00Z',
  },
  'modified-by': {
    name: 'system',
    oid: 'system',
    date: '1970-01-01T00:00:00Z',
  },
}

const createTextFieldFixture = (
  id: string,
  label: string,
  fieldType: 'textField' | 'textArea' = 'textField'
): FormNode => ({
  fieldClass: 'formField',
  fieldType,
  id,
  label: { fi: label },
  metadata: systemMetadata,
  params: {},
  validators: [],
})

const createSingleChoiceFixture = (id: string, label: string): FormNode => ({
  fieldClass: 'formField',
  fieldType: 'singleChoice',
  id,
  label: { fi: label },
  metadata: systemMetadata,
  params: {},
  options: [
    { value: '0', label: { fi: 'Vaihtoehto A' } },
    { value: '1', label: { fi: 'Vaihtoehto B' } },
  ],
})

const legacyExtraFieldDefinitions = [
  { id: 'pw-f-01', label: 'Kenttä 01', value: 'Tekstikentän vastaus' },
  { id: 'pw-f-02', label: 'Kenttä 02', value: 'Toistuva vastaus 1' },
  { id: 'pw-f-03', label: 'Kenttä 03', value: 'Toistuva vastaus 2' },
  { id: 'pw-f-04', label: 'Kenttä 04', value: 'Toistuva vastaus 3' },
  {
    id: 'pw-f-05',
    label: 'Kenttä 05',
    value: 'Pakollisen tekstialueen vastaus',
    fieldType: 'textArea' as const,
  },
  { id: 'pw-f-06', label: 'Kenttä 06', value: 'Kolmas vaihtoehto' },
  { id: 'pw-f-07', label: 'Kenttä 07', value: 'Jatkokysymyksen vastaus' },
  { id: 'pw-f-08', label: 'Kenttä 08', value: 'Lisensiaatin tutkinto' },
  { id: 'pw-f-09', label: 'Kenttä 09', value: 'Toinen vaihtoehto' },
  { id: 'pw-f-10', label: 'Kenttä 10', value: 'En' },
  { id: 'pw-f-11', label: 'Kenttä 11', value: 'Arkkitehti' },
  {
    id: 'pw-f-12',
    label: 'Kenttä 12',
    value: 'Alkuperäinen vastaus',
    editedValue: 'Muokattu vastaus',
    fieldType: 'textArea' as const,
  },
  {
    id: 'pw-f-13',
    label: 'Kenttä 13',
    value: '',
    fieldType: 'singleChoice' as const,
  },
  { id: 'pw-f-14', label: 'Kenttä 14', value: 'Toinen vaihtoehto' },
  {
    id: 'pw-f-15',
    label: 'Kenttä 15',
    value: 'Pudotusvalikon 1. kysymys',
  },
  { id: 'pw-f-16', label: 'Kenttä 16', value: '1,323' },
  {
    id: 'pw-f-17',
    label: 'Kenttä 17',
    value: 'Entinen Neuvostoliitto',
  },
]

const legacyExtraFieldFixtures: FormNode[] = legacyExtraFieldDefinitions.map(
  ({ id, label, fieldType }) =>
    fieldType === 'singleChoice'
      ? createSingleChoiceFixture(id, label)
      : createTextFieldFixture(id, label, fieldType)
)

const hiddenCountingFieldFixture: FormNode = {
  fieldClass: 'formField',
  fieldType: 'attachment',
  id: 'pw-f-18-attachment',
  label: { fi: 'Liitekenttä' },
  metadata: systemMetadata,
  params: {},
  validators: [],
}

const injectEditFieldFormData = async (page: Page, formId: number) => {
  const getResponse = await page.request.get(
    `/lomake-editori/api/forms/${formId}`
  )
  if (!getResponse.ok()) {
    throw new Error(`Failed to fetch form ${formId}`)
  }

  const form = (await getResponse.json()) as {
    name?: Record<string, string>
    content: FormNode[]
    [key: string]: unknown
  }

  const hakukohteet = form.content.find(
    (node) => node.id === 'hakukohteet' || node.fieldType === 'hakukohteet'
  )
  const personInfoModule = form.content.find(
    (node) => node.module === 'person-info' || node.id === 'onr'
  )

  if (!hakukohteet || !personInfoModule) {
    throw new Error('Failed to build self-contained form content')
  }

  const formWithoutTimestamp = { ...form }
  delete formWithoutTimestamp['created-time']

  const updatedForm = {
    ...formWithoutTimestamp,
    content: [
      hakukohteet,
      personInfoModule,
      ...legacyExtraFieldFixtures,
      hiddenCountingFieldFixture,
    ],
  }

  const postResponse = await page.request.post('/lomake-editori/api/forms', {
    data: updatedForm,
  })

  if (!postResponse.ok()) {
    throw new Error(`Failed to persist form ${formId}`)
  }
}

// Testiympäristössä ei ole liitepalvelua, joten liitteen lataus palvelimelle simuloidaan.
const mockAttachmentUpload = async (page: Page): Promise<void> => {
  await page.route('**/hakemus/api/files/signed-upload**', (route) =>
    route.fulfill({
      json: {
        key: 'pw-liite-key',
        'signed-url': '/pw-signed-upload/pw-liite-key',
      },
    })
  )
  await page.route('**/pw-signed-upload/**', (route) =>
    route.fulfill({ status: 200, body: '' })
  )
  await page.route('**/hakemus/api/files/mark-upload-delivered**', (route) =>
    route.fulfill({ status: 201, json: {} })
  )
}

const attachmentContent = '%PDF-1.4\n%%EOF\n'

const addAttachment = async (
  page: Page,
  filename: string,
  content: string = attachmentContent
): Promise<void> => {
  await page.locator('#pw-f-18-attachment-upload-button').setInputFiles({
    name: filename,
    mimeType: 'application/pdf',
    buffer: Buffer.from(content),
  })
  await expect(
    page.locator('.application__form-attachment-check-mark')
  ).toBeVisible()
}

const previewLink = (page: Page) =>
  page.getByRole('link', {
    name: 'Esikatsele liite (avautuu uuteen välilehteen)',
  })

const downloadLink = (page: Page) =>
  page.getByRole('link', { name: 'Lataa liite' })

const removeButton = (page: Page) =>
  page.getByRole('button', { name: 'Poista liite' })

const fetchBlob = (page: Page, url: string) =>
  page.evaluate(async (blobUrl) => {
    const blob = await (await fetch(blobUrl)).blob()
    return { type: blob.type, text: await blob.text() }
  }, url)

const getFormFields = (page: Page) =>
  page.locator('.application__form-content-area .application__form-field')

const getSubmitButton = (page: Page) =>
  page.getByTestId('send-application-button')

const requireModifySecret = (secret: string | null): string => {
  if (!secret) {
    throw new Error(
      'Missing modify secret after bootstrap application creation'
    )
  }
  return secret
}

const requireValue = <T>(value: T | null | undefined, message: string): T => {
  if (value == null) {
    throw new Error(message)
  }
  return value
}

const loginWithStrongAuth = async (
  page: Page,
  target: string
): Promise<void> => {
  const bootstrapResponse = await page.request.post(
    '/hakemus/fake-strong-auth-session'
  )
  expect(bootstrapResponse.ok()).toBeTruthy()

  await page.goto(target)

  const sessionResponse = await page.request.get('/hakemus/auth/session')
  expect(sessionResponse.ok()).toBeTruthy()

  const session = (await sessionResponse.json()) as {
    'logged-in': boolean
    'auth-type': string
  }

  expect(session['logged-in']).toBe(true)
  expect(session['auth-type']).toBe('strong')
}

const allowHakeminenTunnistautuneena = async (
  page: Page,
  formId: number
): Promise<void> => {
  const getResponse = await page.request.get(
    `/lomake-editori/api/forms/${formId}`
  )

  const form = (await getResponse.json()) as {
    properties?: Record<string, unknown>
    [key: string]: unknown
  }

  const formWithoutTimestamp = { ...form }
  delete formWithoutTimestamp['created-time']
  const postResponse = await page.request.post('/lomake-editori/api/forms', {
    data: {
      ...formWithoutTimestamp,
      properties: {
        ...form.properties,
        'allow-hakeminen-tunnistautuneena': true,
      },
    },
  })

  expect(postResponse.ok()).toBeTruthy()
}

test.describe('Hakijan hakemuksen muokkaus', () => {
  let page: Page
  let lomakkeenAvain: string | null = null
  let modifySecret: string | null = null
  let editedPhoneNumber: string = ''

  const seededValues = {
    firstName: 'Etunimi Tokanimi',
    preferredName: 'Etunimi',
    lastName: 'Sukunimi',
    ssn: '020202A0202',
    email: 'test@example.com',
    phone: '0123456789',
    address: 'Katutie 12 B',
    postalCode: '40100',
    homeTown: 'Forssa',
  }

  test.beforeAll(async ({ browser }) => {
    page = await browser.newPage()

    await kirjauduVirkailijanNakymaan(page)
    const lomake = await lisaaLomake(page)
    lomakkeenAvain = unsafeFoldOption(lomake.lomakkeenAvain)
    const lomakkeenId = unsafeFoldOption(lomake.lomakkeenId)

    await teeJaOdotaLomakkeenTallennusta(page, lomakkeenId, async () => {
      await page.getByTestId('form-name-input').fill('Testilomake')
    })
    await injectEditFieldFormData(page, lomakkeenId)

    const formKey = lomakkeenAvain

    await Promise.all([
      waitForResponse(page, 'GET', (url) =>
        url.includes(getLomakkeenHaunOsoite(formKey))
      ),
      page.goto(getHakijanNakymanOsoite(formKey)),
    ])

    await taytaHenkilotietomoduuli(page, {
      'first-name': seededValues.firstName,
      'last-name': seededValues.lastName,
      ssn: seededValues.ssn,
      email: seededValues.email,
      'verify-email': seededValues.email,
      phone: seededValues.phone,
      address: seededValues.address,
      'postal-code': seededValues.postalCode,
      'home-town': seededValues.homeTown,
    })

    await page.getByTestId('first-name-input').press('Tab')
    await expect(page.getByTestId('preferred-name-input')).toHaveValue(
      seededValues.preferredName
    )

    for (const field of legacyExtraFieldDefinitions) {
      if (field.value.length === 0) {
        continue
      }

      const input = page.getByRole('textbox', {
        name: new RegExp(field.label, 'i'),
      })
      await fillField(page, input, field.value)
      await input.press('Tab')
    }

    const [submitResponse] = await Promise.all([
      waitForResponse(page, 'POST', (url) =>
        url.includes(getHakemuksenLahettamisenOsoite())
      ),
      getSubmitButton(page).click(),
    ])
    await expect(
      page.locator('.application__sent-placeholder-text')
    ).toBeVisible()

    const applicationId =
      await getApplicationIdFromSubmitResponse(submitResponse)
    modifySecret = await getApplicationSecretById(page, applicationId)
    requireModifySecret(modifySecret)
  })

  test.afterAll(async ({ request }) => {
    if (lomakkeenAvain) {
      await poistaLomake(request, lomakkeenAvain)
    }
    await page.close()
  })

  test('näyttää hakemuksen muokkausnäkymässä', async () => {
    const secret = requireModifySecret(modifySecret)
    await page.goto(`/hakemus?modify=${secret}`)
    await expect(page.locator('.application__wrapper-element')).toHaveCount(1)
    await expect(getFormFields(page)).toHaveCount(32)
    await expect(page.locator('.application__header')).toHaveText('Testilomake')
    await expect(getSubmitButton(page)).toBeDisabled()
    await expect(page.getByTestId('ssn-input')).toHaveValue('***********')
    await expect(page.getByTestId('phone-input')).toHaveValue(
      seededValues.phone
    )
  })

  test('liitteen voi esikatsella ja ladata ennen hakemuksen lähettämistä', async () => {
    const formKey = requireValue(lomakkeenAvain, 'Missing form key')
    await mockAttachmentUpload(page)
    await page.goto(getHakijanNakymanOsoite(formKey))

    await addAttachment(page, 'liite.pdf')

    const preview = previewLink(page)
    await expect(preview).toHaveAttribute('href', /^blob:/)
    await expect(preview).toHaveAttribute('target', '_blank')
    await expect(preview).toHaveAttribute('rel', 'noopener noreferrer')
    await expect(preview).toHaveAccessibleDescription(/liite\.pdf/)
    const href = requireValue(
      await preview.getAttribute('href'),
      'Missing attachment link'
    )

    const download = downloadLink(page)
    await expect(download).toHaveAttribute('href', href)
    await expect(download).toHaveAttribute('download', 'liite.pdf')

    // Tyyppi tunnistetaan tiedoston sisällöstä
    expect(await fetchBlob(page, href)).toEqual({
      type: 'application/pdf',
      text: attachmentContent,
    })

    // Latauksen jälkeen muistutetaan poistamaan tiedosto yhteiskäyttöiseltä koneelta
    const downloadEvent = page.waitForEvent('download')
    await download.click()
    expect((await downloadEvent).suggestedFilename()).toBe('liite.pdf')
    const dialog = page.getByRole('dialog', {
      name: 'Liite ladattiin onnistuneesti',
    })
    await expect(dialog).toBeVisible()
    await expect(dialog).toHaveAccessibleDescription(
      'Jos latasit tiedoston yhteiskäyttöiselle tietokoneelle, muista poistaa se käytön jälkeen.'
    )
    await expect(
      dialog.getByRole('heading', { name: 'Liite ladattiin onnistuneesti' })
    ).toBeFocused()
    // Modaalin voi sulkea sekä kulman sulkupainikkeesta että Sulje-painikkeesta
    const closeButtons = dialog.getByRole('button', { name: 'Sulje' })
    await expect(closeButtons).toHaveCount(2)
    await closeButtons.first().click()
    await expect(dialog).toBeHidden()

    await download.click()
    await expect(dialog).toBeVisible()
    await closeButtons.last().click()
    await expect(dialog).toBeHidden()
  })

  test('liitteen toimintojen selite näytetään työkaluvihjeenä', async () => {
    const formKey = requireValue(lomakkeenAvain, 'Missing form key')
    await mockAttachmentUpload(page)
    await page.goto(getHakijanNakymanOsoite(formKey))

    await addAttachment(page, 'liite.pdf')
    const tooltip = page
      .locator('.application__attachment-action-tooltip')
      .filter({ hasText: 'Esikatsele liite' })

    await expect(tooltip).toBeHidden()
    await previewLink(page).hover()
    await expect(tooltip).toBeVisible()
    // Esikatselu avautuu uuteen välilehteen, joten vihjeessä on uuden ikkunan kuvake
    await expect(tooltip.locator('.zmdi-open-in-new')).toBeVisible()
    await expect(
      page
        .locator('.application__attachment-action-tooltip')
        .filter({ hasText: 'Lataa liite' })
        .locator('.zmdi-open-in-new')
    ).toHaveCount(0)
    await page.keyboard.press('Escape')
    await expect(tooltip).toBeHidden()

    await page.mouse.move(0, 0)
    await downloadLink(page).focus()
    await page.keyboard.press('Shift+Tab')
    await expect(previewLink(page)).toBeFocused()
    await expect(tooltip).toBeVisible()
  })

  test('liitteen poistoa vahvistettaessa muut toiminnot piilotetaan', async () => {
    const formKey = requireValue(lomakkeenAvain, 'Missing form key')
    await mockAttachmentUpload(page)
    await page.goto(getHakijanNakymanOsoite(formKey))

    await addAttachment(page, 'liite.pdf')
    const href = requireValue(
      await downloadLink(page).getAttribute('href'),
      'Missing attachment link'
    )

    // Ruudunlukija kertoo, että liite on lisätty
    await expect(page.locator('.visually-hidden[role="status"]')).toContainText(
      'Liite lisätty: liite.pdf'
    )

    await removeButton(page).click()
    const cancel = page.getByRole('button', { name: 'Älä poista' })
    const confirm = page.getByRole('button', { name: 'Vahvista poisto' })
    await expect(confirm).toBeFocused()
    // Valkoisen tekstin kontrasti taustaa vasten on vähintään 4,5:1
    await page.mouse.move(0, 0)
    await expect(confirm).toHaveCSS('background-color', 'rgb(221, 34, 34)')
    // Hiirellä avattaessa fokusrengasta ei näytetä
    await expect(confirm).toHaveCSS('box-shadow', 'none')
    await expect(previewLink(page)).toHaveCount(0)
    await expect(downloadLink(page)).toHaveCount(0)
    await expect(removeButton(page)).toHaveCount(0)

    await cancel.click()
    await expect(removeButton(page)).toBeFocused()
    await expect(previewLink(page)).toBeVisible()

    // Näppäimistöllä avattaessa fokusrengas näytetään
    await page.keyboard.press('Enter')
    await expect(confirm).toBeFocused()
    await expect(confirm).not.toHaveCSS('box-shadow', 'none')
    await page.keyboard.press('Shift+Tab')
    await expect(cancel).toBeFocused()
    await page.keyboard.press('Enter')
    await expect(removeButton(page)).toBeFocused()

    await removeButton(page).click()
    await confirm.click()
    await expect(page.getByText('liite.pdf')).toHaveCount(0)
    // Poistetun liitteen osoite vapautetaan selaimen muistista
    await expect(fetchBlob(page, href)).rejects.toThrow()
  })

  test('liitettä, jota selain ei osaa näyttää, voi vain ladata', async () => {
    const formKey = requireValue(lomakkeenAvain, 'Missing form key')
    await mockAttachmentUpload(page)
    await page.goto(getHakijanNakymanOsoite(formKey))

    // Tiedostopääte ei ratkaise tyyppiä, vaan tiedoston sisältö
    const content = '<html><body>liite</body></html>'
    await addAttachment(page, 'liite.pdf', content)

    await expect(previewLink(page)).toHaveCount(0)
    await expect(downloadLink(page)).toHaveAttribute('download', 'liite.pdf')
    const href = requireValue(
      await downloadLink(page).getAttribute('href'),
      'Missing attachment link'
    )
    expect(await fetchBlob(page, href)).toEqual({
      type: 'application/octet-stream',
      text: content,
    })
  })

  test('hakemuksen muokkauksessa lisätyn liitteen voi esikatsella lähettämiseen asti', async () => {
    const secret = requireModifySecret(modifySecret)
    await mockAttachmentUpload(page)
    await page.goto(`/hakemus?modify=${secret}`)

    await addAttachment(page, 'liite.pdf')
    await expect(previewLink(page)).toBeVisible()
    const href = requireValue(
      await downloadLink(page).getAttribute('href'),
      'Missing attachment link'
    )

    // Liitettä ei ole oikeasti tallennettu, joten myös lähetys simuloidaan
    const submitUrl = '**/hakemus/api/application'
    await page.route(submitUrl, (route) =>
      route.request().method() === 'PUT'
        ? route.fulfill({ status: 200, json: {} })
        : route.continue()
    )
    try {
      await getSubmitButton(page).click()
      await expect(previewLink(page)).toHaveCount(0)
      await expect(downloadLink(page)).toHaveCount(0)
      // Lähetetyn hakemuksen liitteiden osoitteet vapautetaan selaimen muistista
      await expect(fetchBlob(page, href)).rejects.toThrow()
    } finally {
      await page.unroute(submitUrl)
    }
  })

  test('näyttää oikeat aiemmin täytetyt vastaukset', async () => {
    const secret = requireModifySecret(modifySecret)
    await page.goto(`/hakemus?modify=${secret}`)

    // Odotetaan, että postinumeron perusteella automaattisesti täyttyvä
    // postitoimipaikka on latautunut – merkki siitä, että lomake on valmis.
    await expect(page.getByTestId('postal-office-input')).toHaveValue(
      'JYVÄSKYLÄ'
    )

    await expect(page.getByTestId('first-name-input')).toHaveValue(
      seededValues.firstName
    )
    await expect(page.getByTestId('preferred-name-input')).toHaveValue(
      seededValues.preferredName
    )
    await expect(page.getByTestId('last-name-input')).toHaveValue(
      seededValues.lastName
    )
    await expect(page.getByTestId('ssn-input')).toHaveValue('***********')
    await expect(page.getByTestId('email-input')).toHaveValue(
      seededValues.email
    )
    await expect(page.getByTestId('verify-email-input')).toHaveValue(
      seededValues.email
    )
    await expect(page.getByTestId('phone-input')).toHaveValue(
      seededValues.phone
    )
    await expect(page.getByTestId('address-input')).toHaveValue(
      seededValues.address
    )
    await expect(page.getByTestId('postal-code-input')).toHaveValue(
      seededValues.postalCode
    )
    expect(
      await getDropdownOptionValue(page.getByTestId('home-town-input'))
    ).toBe('061') // Forssa

    const extraFieldsToCheck = legacyExtraFieldDefinitions.filter(
      (field) => field.value.length > 0 && field.fieldType !== 'singleChoice'
    )
    for (const field of extraFieldsToCheck) {
      const input = page.getByRole('textbox', {
        name: new RegExp(field.label, 'i'),
      })
      await expect(input).toHaveValue(field.value)
    }

    // pw-f-13 on singleChoice ilman valittua vaihtoehtoa
    const pw13Field = page
      .locator('.application__form-field')
      .filter({ hasText: 'Kenttä 13' })
    await expect(pw13Field.locator('input[type="radio"]:checked')).toHaveCount(
      0
    )
  })

  test('muuttaa arvoja virheellisiksi ja näyttää virheet', async () => {
    const secret = requireModifySecret(modifySecret)
    await page.goto(`/hakemus?modify=${secret}`)

    await expect(page.getByTestId('phone-input')).toHaveValue(
      seededValues.phone
    )
    await expect(
      page.locator('.application__invalid-field-status-title')
    ).toHaveCount(0)

    await fillField(page, page.getByTestId('phone-input'), '420noscope')
    await page.getByTestId('phone-input').press('Tab')

    await expect(getSubmitButton(page)).toBeDisabled()
    await expect(
      page.locator('.application__invalid-field-status-title')
    ).toHaveCount(1)
    await expect(
      page.locator('.application__invalid-field-status-title')
    ).toContainText('Tarkista')

    await page.locator('.application__invalid-field-status-title').click()
    await expect(page.locator('.application__invalid-fields')).toContainText(
      'Matkapuhelin'
    )
  })

  test('muuttaa arvoja ja tallentaa hakemuksen', async () => {
    const secret = requireModifySecret(modifySecret)
    await page.goto(`/hakemus?modify=${secret}`)

    await expect(
      page.locator('.application__invalid-field-status-title')
    ).toHaveCount(0)

    editedPhoneNumber = Math.floor(Math.random() * 10000000).toString()
    await fillField(page, page.getByTestId('phone-input'), editedPhoneNumber)
    await page.getByTestId('phone-input').press('Tab')

    const editedField = page.getByRole('textbox', { name: /Kenttä 12/i })
    await fillField(page, editedField, 'Muokattu vastaus')
    await editedField.press('Tab')
    await expect(editedField).toHaveValue('Muokattu vastaus')

    await expect(
      page.locator('.application__invalid-field-status-title')
    ).toHaveCount(0)

    await expect(getSubmitButton(page)).toBeEnabled({ timeout: 30000 })
    await getSubmitButton(page).click()
    await expect(
      page.locator('.application__sent-placeholder-text')
    ).toBeVisible()

    const displayedValues = await page
      .locator('.application__text-field-paragraph')
      .allTextContents()
    expect(displayedValues).toContain(editedPhoneNumber)
    expect(displayedValues).toContain('Muokattu vastaus')
    expect(displayedValues).toContain('Tekstikentän vastaus')
    expect(displayedValues).toContain('Toistuva vastaus 1')
    expect(displayedValues).toContain('Toistuva vastaus 2')
    expect(displayedValues).toContain('Toistuva vastaus 3')
    expect(displayedValues).toContain('Pakollisen tekstialueen vastaus')
    expect(displayedValues).toContain('Kolmas vaihtoehto')
    expect(displayedValues).toContain('Jatkokysymyksen vastaus')
    expect(displayedValues).toContain('Lisensiaatin tutkinto')
    expect(displayedValues).toContain('Toinen vaihtoehto')
    expect(displayedValues).toContain('En')
    expect(displayedValues).toContain('Arkkitehti')
    expect(displayedValues).toContain('Pudotusvalikon 1. kysymys')
    expect(displayedValues).toContain('1,323')
    expect(displayedValues).toContain('Entinen Neuvostoliitto')
  })
})

// Lukittu kenttä näyttää lukkoikonin kentän vieressä
const lockIcon = (field: Locator) =>
  field
    .page()
    .locator('.application__input-container')
    .filter({ has: field })
    .locator('.application__lock-icon-container')

test.describe('Hakijan hakemuksen muokkaus vahvasti tunnistautuneena', () => {
  let page: Page
  let lomakkeenAvain: string | null = null
  let lomakkeenId: number | null = null
  // The Finnish citizenship is locked only in a haku with the kk application
  // payment. Such a haku requires the payment module on its form, which also
  // changes the nationality question, so the haku has a form of its own.
  let maksullisenHaunLomakkeenAvain: string | null = null
  const maksullisenHaunOid = luoTestiHaunOid()
  const maksullisenHaunHakukohdeOid = `1.2.246.562.20.${Date.now()}`

  test.beforeAll(async ({ browser }) => {
    // Two forms are created and the payment module is added to one of them
    test.setTimeout(120000)
    page = await browser.newPage()
    await kirjauduVirkailijanNakymaan(page)
    const lomake = await lisaaLomake(page)
    lomakkeenAvain = unsafeFoldOption(lomake.lomakkeenAvain)
    lomakkeenId = unsafeFoldOption(lomake.lomakkeenId)

    await teeJaOdotaLomakkeenTallennusta(page, lomakkeenId, async () => {
      await page
        .getByTestId('form-name-input')
        .fill('Vahvasti tunnistautuneen testilomake')
    })
    await allowHakeminenTunnistautuneena(page, lomakkeenId)

    const maksullisenHaunLomake = await lisaaLomake(page)
    maksullisenHaunLomakkeenAvain = unsafeFoldOption(
      maksullisenHaunLomake.lomakkeenAvain
    )
    const maksullisenHaunLomakkeenId = unsafeFoldOption(
      maksullisenHaunLomake.lomakkeenId
    )
    await allowHakeminenTunnistautuneena(page, maksullisenHaunLomakkeenId)
    // Adding the payment module requires a superuser
    const superuserPage = await browser.newPage()
    await kirjauduVirkailijanNakymaan(superuserPage, 'SUPERUSER')
    const moduulinLisays = await superuserPage.request.put(
      `/lomake-editori/api/forms/${maksullisenHaunLomakkeenAvain}/upsert-kk-application-payment-module`
    )
    expect(moduulinLisays.ok()).toBeTruthy()
    await superuserPage.close()
    await asetaTestiHaku(page, {
      oid: maksullisenHaunOid,
      ataruLomakeAvain: maksullisenHaunLomakkeenAvain,
      hakukohdeOids: [maksullisenHaunHakukohdeOid],
      kohdejoukkoUri: 'haunkohdejoukko_12#1',
      maksullinenKkHaku: true,
    })
    await asetaTestiHakukohde(page, {
      oid: maksullisenHaunHakukohdeOid,
      hakuOid: maksullisenHaunOid,
      hakukohteenNimet: { kieli_fi: 'Hakemusmaksullinen testihakukohde' },
    })
  })

  test.afterAll(async ({ request }) => {
    await poistaTestiHakukohde(request, maksullisenHaunHakukohdeOid)
    await poistaTestiHaku(request, maksullisenHaunOid)
    if (maksullisenHaunLomakkeenAvain) {
      await poistaLomake(request, maksullisenHaunLomakkeenAvain)
    }
    if (lomakkeenAvain) {
      await poistaLomake(request, lomakkeenAvain)
    }
    await page.close()
  })

  test('henkilötietomoduulin Suomi.fi-linkki avautuu uuteen ikkunaan', async () => {
    const formKey = requireValue(lomakkeenAvain, 'Missing form key')

    await loginWithStrongAuth(page, getHakijanNakymanOsoite(formKey))

    const link = page.getByRole('link', { name: 'Suomi.fi:ssä.' })

    await expect(link).toHaveAttribute(
      'href',
      'https://www.suomi.fi/omat-tiedot/henkilotiedot'
    )
    await expect(link).toHaveAttribute('target', '_blank')
    await expect(link).toHaveAttribute('rel', /noopener/)
    await expect(link).toHaveAccessibleName(
      'Suomi.fi:ssä. (avautuu uuteen välilehteen)'
    )
  })

  test('lukitsee kotikunnan muttei kansalaisuutta haussa ilman hakemusmaksua kun haetaan vahvasti tunnistautuneena', async () => {
    const formKey = requireValue(lomakkeenAvain, 'Missing form key')

    await loginWithStrongAuth(page, getHakijanNakymanOsoite(formKey))

    await fillField(
      page,
      page.getByTestId('email-input'),
      'auth-test@example.com'
    )
    await fillField(
      page,
      page.getByTestId('verify-email-input'),
      'auth-test@example.com'
    )
    await fillField(page, page.getByTestId('phone-input'), '0401234567')
    await fillField(page, page.getByTestId('address-input'), 'Testikatu 1 A 2')
    await fillField(page, page.getByTestId('postal-code-input'), '40100')
    await page.getByTestId('postal-code-input').press('Tab')
    await fillField(page, page.getByTestId('postal-office-input'), 'JYVÄSKYLÄ')
    // The Finnish citizenship is not locked in a haku without the kk
    // application payment
    const nationality = page
      .getByRole('combobox', { name: /Kansalaisuus/i })
      .first()
    await expect(nationality).toBeEnabled()
    await expect(lockIcon(nationality)).toHaveCount(0)
    await selectOption(page, nationality, { label: 'Suomi' })
    await selectOption(page, page.getByTestId('language-input'), {
      label: 'suomi',
    })

    await expect(getSubmitButton(page)).toBeEnabled()

    const [submitResponse] = await Promise.all([
      waitForResponse(page, 'POST', (url) =>
        url.includes(getHakemuksenLahettamisenOsoite())
      ),
      getSubmitButton(page).click(),
    ])
    await expect(
      page.locator('.application__sent-placeholder-text')
    ).toBeVisible()

    const applicationId =
      await getApplicationIdFromSubmitResponse(submitResponse)
    const hakijaSecret = await getApplicationSecretById(page, applicationId)

    // Clear the strong-auth session to verify that locking is based on
    // the application's :tunnistautuminen key, not the current session.
    await page.context().clearCookies()

    await page.goto(`/hakemus?modify=${hakijaSecret}`)

    const homeTownInput = page.getByTestId('home-town-input')
    await expect(homeTownInput).toBeDisabled()
    expect(await getDropdownOptionValue(homeTownInput)).toBe('853') // Jyväskylä

    // The nationality is uneditable for the applicant in an edit
    const editedNationality = page
      .getByRole('combobox', { name: /Kansalaisuus/i })
      .first()
    await expect(editedNationality).toBeDisabled()
    expect(await getDropdownOptionValue(editedNationality)).toBe('246')
  })

  test('lukitsee Suomen kansalaisuuden hakemusmaksullisessa haussa', async () => {
    await loginWithStrongAuth(page, `/hakemus/haku/${maksullisenHaunOid}`)

    // The Finnish citizenship by strong authentication is prefilled and locked,
    // and another citizenship can be added on a row of its own
    const nationalities = page.getByRole('combobox', { name: /Kansalaisuus/i })
    await expect(nationalities.first()).toBeDisabled()
    await expect(lockIcon(nationalities.first())).toBeVisible()
    expect(await getDropdownOptionValue(nationalities.first())).toBe('246')
    const nationalityGroup = page
      .locator('.application__question-group')
      .filter({ has: nationalities.first() })
    await nationalityGroup
      .getByRole('button', { name: 'Lisää kansalaisuus' })
      .click()
    await expect(nationalities).toHaveCount(2)
    await selectOption(page, nationalities.nth(1), { label: 'Ruotsi' })
    await expect(
      nationalityGroup.getByRole('button', {
        name: 'Poista vastausvaihtoehto',
      })
    ).toHaveCount(1)
  })

  // Lähettää hakemuksen vahvasti tunnistautuneena ja palauttaa hakemuksen avaimen
  const submitApplicationWithSession = async (
    sessionPage: Page
  ): Promise<string> => {
    const formKey = requireValue(lomakkeenAvain, 'Missing form key')
    // The fake person service gives the application the person oid 1.2.3.4.5.6,
    // so the session is created for the same person
    const bootstrapResponse = await sessionPage.request.post(
      '/hakemus/fake-strong-auth-session?person-oid=1.2.3.4.5.6'
    )
    expect(bootstrapResponse.ok()).toBeTruthy()
    await sessionPage.goto(getHakijanNakymanOsoite(formKey))

    await fillField(
      sessionPage,
      sessionPage.getByTestId('email-input'),
      'session-edit@example.com'
    )
    await fillField(
      sessionPage,
      sessionPage.getByTestId('verify-email-input'),
      'session-edit@example.com'
    )
    await fillField(
      sessionPage,
      sessionPage.getByTestId('phone-input'),
      '0401234567'
    )
    await fillField(
      sessionPage,
      sessionPage.getByTestId('address-input'),
      'Testikatu 1 A 2'
    )
    await fillField(
      sessionPage,
      sessionPage.getByTestId('postal-code-input'),
      '40100'
    )
    await sessionPage.getByTestId('postal-code-input').press('Tab')
    await fillField(
      sessionPage,
      sessionPage.getByTestId('postal-office-input'),
      'JYVÄSKYLÄ'
    )
    await selectOption(
      sessionPage,
      sessionPage.getByRole('combobox', { name: /Kansalaisuus/i }).first(),
      { label: 'Suomi' }
    )
    await selectOption(sessionPage, sessionPage.getByTestId('language-input'), {
      label: 'suomi',
    })

    const [submitResponse] = await Promise.all([
      waitForResponse(sessionPage, 'POST', (url) =>
        url.includes(getHakemuksenLahettamisenOsoite())
      ),
      getSubmitButton(sessionPage).click(),
    ])
    const applicationId =
      await getApplicationIdFromSubmitResponse(submitResponse)
    const hakijaSecret = await getApplicationSecretById(
      sessionPage,
      applicationId
    )
    const applicationResponse = await sessionPage.request.get(
      `/hakemus/api/application?secret=${hakijaSecret}`
    )
    const applicationKey = (
      (await applicationResponse.json()) as { application: { key: string } }
    ).application.key
    return applicationKey
  }

  test('avaa ja tallentaa hakemuksen oppijan sessiolla ilman salaisuutta', async ({
    browser,
  }) => {
    const sessionPage = await browser.newPage()
    const applicationKey = await submitApplicationWithSession(sessionPage)

    // The population register data has changed after the application was
    // submitted: the new session has a different home town
    const changedSessionResponse = await sessionPage.request.post(
      '/hakemus/fake-strong-auth-session?person-oid=1.2.3.4.5.6&home-town=091'
    )
    expect(changedSessionResponse.ok()).toBeTruthy()

    await sessionPage.goto(`/hakemus/auth/application/${applicationKey}`)

    // The applicant is told how long the application can be edited
    await expect(
      sessionPage.getByRole('heading', { name: 'Hakemuksen muokkaaminen' })
    ).toBeVisible()
    await expect(
      sessionPage.getByText(
        /Kirjautuminen on voimassa neljä tuntia kirjautumisesta\. Voit muokata hakemustasi \d{1,2}\.\d{1,2}\.\d{4} klo \d{2}:\d{2} asti\./
      )
    ).toBeVisible()

    // The notification is a modal dialog: focus is moved into it, keyboard
    // navigation stays inside it and the application behind it is inert
    const editTimeDialog = sessionPage.getByRole('dialog', {
      name: 'Hakemuksen muokkaaminen',
    })
    await expect(editTimeDialog).toBeVisible()
    await expect(editTimeDialog).toHaveAccessibleDescription(
      /Voit muokata hakemustasi/
    )
    const closeButton = editTimeDialog.getByRole('button', { name: 'Sulje' })
    const okButton = editTimeDialog.getByRole('button', { name: 'Selvä' })
    await expect(
      editTimeDialog.getByRole('heading', { name: 'Hakemuksen muokkaaminen' })
    ).toBeFocused()
    await sessionPage.keyboard.press('Tab')
    await expect(closeButton).toBeFocused()
    await sessionPage.keyboard.press('Tab')
    await expect(okButton).toBeFocused()
    await sessionPage.keyboard.press('Shift+Tab')
    await expect(closeButton).toBeFocused()
    expect(
      await editTimeDialog.evaluate((dialog) => dialog.matches(':modal'))
    ).toBe(true)
    await sessionPage.keyboard.press('Escape')
    await expect(editTimeDialog).toBeHidden()

    // The notification is shown again on a new visit and closed with the button
    await sessionPage.reload()
    await sessionPage.getByRole('button', { name: 'Selvä' }).click()
    await expect(editTimeDialog).toBeHidden()

    // The logout menu opens below the name also when the page has been scrolled
    const nameButton = sessionPage.getByRole('button', {
      name: 'Vahvasti Tunnistautunut',
    })
    const logoutMenu = sessionPage.locator('#application-logout-menu')
    await sessionPage.mouse.wheel(0, 1500)
    await expect(nameButton).toHaveAttribute('aria-expanded', 'false')
    await nameButton.click()
    await expect(nameButton).toHaveAttribute('aria-expanded', 'true')
    await expect(logoutMenu).toBeInViewport()
    const nameBox = requireValue(
      await nameButton.boundingBox(),
      'Missing name button'
    )
    const menuBox = requireValue(
      await logoutMenu.boundingBox(),
      'Missing logout menu'
    )
    expect(Math.abs(menuBox.y - (nameBox.y + nameBox.height))).toBeLessThan(20)
    await nameButton.click()
    await expect(logoutMenu).toBeHidden()

    // Logging out can be started with the keyboard, is confirmed in the same
    // kind of dialog and can be cancelled
    await nameButton.focus()
    await sessionPage.keyboard.press('Enter')
    await expect(logoutMenu).toBeVisible()
    await sessionPage.keyboard.press('Tab')
    await expect(
      sessionPage.getByTestId('tunnistautuminen-button')
    ).toBeFocused()
    await sessionPage.keyboard.press('Enter')
    const logoutDialog = sessionPage.getByRole('dialog', {
      name: 'Haluatko kirjautua ulos?',
    })
    await expect(logoutDialog).toBeVisible()
    await expect(
      logoutDialog.getByRole('button', { name: 'Kirjaudu ulos' })
    ).toBeVisible()
    await logoutDialog.getByRole('button', { name: 'Peruuta' }).click()
    await expect(logoutDialog).toBeHidden()

    // The locked data of the session is shown already before saving
    await expect(sessionPage.getByTestId('home-town-input')).toHaveValue(
      'Helsinki'
    )
    await expect(sessionPage.getByTestId('home-town-input')).toBeDisabled()

    await expect(sessionPage.getByTestId('phone-input')).toHaveValue(
      '0401234567'
    )
    await fillField(
      sessionPage,
      sessionPage.getByTestId('phone-input'),
      '0407654321'
    )
    const [editResponse] = await Promise.all([
      waitForResponse(sessionPage, 'PUT', (url) =>
        url.includes('/hakemus/api/oppija/application')
      ),
      getSubmitButton(sessionPage).click(),
    ])
    expect(editResponse.ok()).toBeTruthy()
    const editedApplicationId =
      await getApplicationIdFromSubmitResponse(editResponse)
    const editedSecret = await getApplicationSecretById(
      sessionPage,
      editedApplicationId
    )
    const editedApplication = (await (
      await sessionPage.request.get(
        `/hakemus/api/application?secret=${editedSecret}`
      )
    ).json()) as { application: { answers: { key: string; value: unknown }[] } }
    expect(
      editedApplication.application.answers.find((a) => a.key === 'phone')
        ?.value
    ).toBe('0407654321')
    expect(
      editedApplication.application.answers.find((a) => a.key === 'home-town')
        ?.value
    ).toBe('091')

    // Changes made in a tab opened before the latest save are not saved
    const tabs = await browser.newContext()
    await tabs.addCookies(await sessionPage.context().cookies())
    const openForEditing = async () => {
      const tab = await tabs.newPage()
      await tab.goto(`/hakemus/auth/application/${applicationKey}`)
      await tab.getByRole('button', { name: 'Selvä' }).click()
      await expect(tab.getByTestId('phone-input')).toHaveValue('0407654321')
      return tab
    }
    const staleTab = await openForEditing()
    const latestTab = await openForEditing()
    await fillField(
      latestTab,
      latestTab.getByTestId('phone-input'),
      '0401111111'
    )
    const [latestResponse] = await Promise.all([
      waitForResponse(latestTab, 'PUT', (url) =>
        url.includes('/hakemus/api/oppija/application')
      ),
      getSubmitButton(latestTab).click(),
    ])
    expect(latestResponse.ok()).toBeTruthy()
    await fillField(staleTab, staleTab.getByTestId('phone-input'), '0402222222')
    const [staleResponse] = await Promise.all([
      waitForResponse(staleTab, 'PUT', (url) =>
        url.includes('/hakemus/api/oppija/application')
      ),
      getSubmitButton(staleTab).click(),
    ])
    expect(staleResponse.status()).toBe(400)
    await expect(
      staleTab.getByText(
        'Muutoksia ei tallennettu, koska hakemusta on muokattu sen avaamisen jälkeen',
        { exact: false }
      )
    ).toBeVisible()

    // A session expiry warning closes the notification modal, which would
    // otherwise leave the warning unusable behind the modal dialog
    const expiringTab = await tabs.newPage()
    await expiringTab.clock.install()
    await expiringTab.route('**/hakemus/auth/session', async (route) => {
      const response = await route.fetch()
      const session = (await response.json()) as Record<string, unknown>
      await route.fulfill({
        response,
        json: { ...session, 'seconds-left': 605 },
      })
    })
    // The application is shown in the language it was sent in, and the page
    // language follows it, although the link asks for Swedish
    await expiringTab.goto(
      `/hakemus/auth/application/${applicationKey}?lang=sv`
    )
    await expect(expiringTab.locator('html')).toHaveAttribute('lang', 'fi')
    const expiringTabDialog = expiringTab.getByRole('dialog', {
      name: 'Hakemuksen muokkaaminen',
    })
    await expect(expiringTabDialog).toBeVisible()
    // The application key is in the path, so it is not added as a parameter
    expect(new URL(expiringTab.url()).searchParams.has('application-key')).toBe(
      false
    )
    await expiringTab.clock.fastForward('00:10')
    await expect(
      expiringTab.getByRole('heading', { name: 'Istuntosi on vanhentumassa' })
    ).toBeVisible()
    await expect(expiringTabDialog).toBeHidden()
    await expiringTab
      .getByRole('button', { name: 'Jatka palvelun käyttöä' })
      .click()
    await tabs.close()

    // Without a session the applicant is sent to log in
    await sessionPage.context().clearCookies()
    const redirect = await sessionPage.request.get(
      `/hakemus/auth/application/${applicationKey}`,
      { maxRedirects: 0 }
    )
    expect(redirect.status()).toBe(302)
    expect(redirect.headers()['location']).toContain('/hakemus/auth/oppija')

    await sessionPage.close()
  })

  // Testiympäristössä ei ole liitepalvelua, joten tallennetut liitteet lisätään hakemukseen
  // vasta selaimessa ja allekirjoitettu osoite sekä tallennuspalvelu simuloidaan.
  const savedAttachmentFieldId = 'pw-tallennettu-liite'
  const savedImageKey = 'pw-tallennettu-png'
  // 1 × 1 -kokoinen PNG-kuva. Kuva esikatsellaan, koska testiselaimessa ei ole
  // PDF-katselinta, joten PDF ladattaisiin välilehden sijaan koneelle.
  const savedImageContent = Buffer.from(
    'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==',
    'base64'
  )
  const savedDocumentKey = 'pw-tallennettu-docx'

  const savedAttachmentMetadata = (
    key: string,
    filename: string,
    contentType: string,
    virusScanStatus = 'done'
  ) => ({
    key,
    filename,
    'content-type': contentType,
    size: attachmentContent.length,
    'virus-scan-status': virusScanStatus,
    final: true,
    uploaded: '2026-01-01T00:00:00.000Z',
  })

  const openApplicationWithSavedAttachments = async (
    sessionPage: Page,
    applicationKey: string
  ): Promise<string[]> => {
    await sessionPage.route(
      `**/hakemus/api/oppija/application/${applicationKey}`,
      async (route) => {
        const response = await route.fetch()
        const body = (await response.json()) as {
          form: { content: FormNode[] }
          application: { answers: Record<string, unknown>[] }
        }
        body.form.content.push({
          fieldClass: 'formField',
          fieldType: 'attachment',
          id: savedAttachmentFieldId,
          label: { fi: 'Tallennetut liitteet' },
          metadata: systemMetadata,
          params: {},
          validators: [],
        })
        body.application.answers.push({
          key: savedAttachmentFieldId,
          fieldType: 'attachment',
          label: { fi: 'Tallennetut liitteet' },
          value: [
            savedAttachmentMetadata(
              savedImageKey,
              'tallennettu.png',
              'image/png'
            ),
            savedAttachmentMetadata(
              savedDocumentKey,
              'tallennettu.docx',
              'application/vnd.openxmlformats-officedocument.wordprocessingml.document'
            ),
            savedAttachmentMetadata(
              'pw-tarkastamaton-pdf',
              'tarkastamaton.pdf',
              'application/pdf',
              'not_started'
            ),
          ],
        })
        await route.fulfill({ response, json: body })
      }
    )
    const signedUrlRequests: string[] = []
    await sessionPage.route(
      '**/hakemus/api/files/*/signed-download**',
      (route) => {
        const url = new URL(route.request().url())
        signedUrlRequests.push(`${url.pathname}${url.search}`)
        const key = url.pathname.split('/').slice(-2)[0]
        return route.fulfill({ json: { url: `/pw-s3/${key}` } })
      }
    )
    await sessionPage.context().route('**/pw-s3/**', (route) =>
      route.fulfill({
        status: 200,
        body: route.request().url().endsWith(savedImageKey)
          ? savedImageContent
          : attachmentContent,
      })
    )
    await sessionPage.goto(`/hakemus/auth/application/${applicationKey}`)
    await sessionPage.getByRole('button', { name: 'Selvä' }).click()
    return signedUrlRequests
  }

  const isObjectUrlReleased = (page: Page, url: string) =>
    page.evaluate(async (objectUrl) => {
      try {
        await fetch(objectUrl)
        return false
      } catch {
        return true
      }
    }, url)

  const savedAttachmentRow = (page: Page, filename: string) =>
    page
      .locator('.application__attachment-filename-list-item')
      .filter({ hasText: filename })

  const savedPreviewButton = (row: Locator) =>
    row.getByRole('button', {
      name: 'Esikatsele liite (avautuu uuteen välilehteen)',
    })

  const savedDownloadButton = (row: Locator) =>
    row.getByRole('button', { name: 'Lataa liite' })

  test('tallennetun liitteen voi esikatsella ja ladata vahvasti tunnistautuneena', async ({
    browser,
  }) => {
    const sessionPage = await browser.newPage()
    const applicationKey = await submitApplicationWithSession(sessionPage)
    const signedUrlRequests = await openApplicationWithSavedAttachments(
      sessionPage,
      applicationKey
    )

    const imageRow = savedAttachmentRow(sessionPage, 'tallennettu.png')
    const documentRow = savedAttachmentRow(sessionPage, 'tallennettu.docx')
    await expect(savedPreviewButton(imageRow)).toHaveAccessibleDescription(
      /tallennettu\.png/
    )
    await expect(savedDownloadButton(imageRow)).toBeVisible()
    // Esikatselun vihjeessä on uuden ikkunan kuvake
    await expect(
      imageRow
        .locator('.application__attachment-action-tooltip')
        .filter({ hasText: 'Esikatsele liite' })
        .locator('.zmdi-open-in-new')
    ).toHaveCount(1)
    // Liitettä, jota selain ei osaa näyttää, voi vain ladata
    await expect(savedPreviewButton(documentRow)).toHaveCount(0)
    await expect(savedDownloadButton(documentRow)).toBeVisible()
    // Liitettä, jonka virustarkistus on kesken, ei voi vielä avata
    const unscannedRow = savedAttachmentRow(sessionPage, 'tarkastamaton.pdf')
    await expect(unscannedRow).toBeVisible()
    await expect(savedDownloadButton(unscannedRow)).toHaveCount(0)
    // Tiedostoa ei haeta ennen kuin hakija avaa sen
    expect(signedUrlRequests).toEqual([])

    // Esikatselu avautuu uuteen välilehteen selaimen muistista
    const [previewTab] = await Promise.all([
      sessionPage.context().waitForEvent('page'),
      savedPreviewButton(imageRow).click(),
    ])
    await expect.poll(() => previewTab.url()).toMatch(/^blob:/)
    expect(await previewTab.evaluate(() => window.opener)).toBeNull()
    const previewUrl = previewTab.url()
    expect((await fetchBlob(sessionPage, previewUrl)).type).toBe('image/png')
    expect(signedUrlRequests).toEqual([
      `/hakemus/api/files/${savedImageKey}/signed-download?application-key=${applicationKey}`,
    ])
    await previewTab.close()

    // Lataus käyttää jo haettua kopiota ja näyttää muistutuksen
    const [download] = await Promise.all([
      sessionPage.waitForEvent('download'),
      savedDownloadButton(imageRow).click(),
    ])
    expect(download.suggestedFilename()).toBe('tallennettu.png')
    expect(signedUrlRequests).toHaveLength(1)
    const dialog = sessionPage.getByRole('dialog', {
      name: 'Liite ladattiin onnistuneesti',
    })
    await expect(dialog).toBeVisible()
    await dialog.getByRole('button', { name: 'Sulje' }).last().click()
    await expect(dialog).toBeHidden()

    // Muun tiedoston lataus hakee sen erikseen ja tallentaa sen yleisellä tyypillä
    const [documentDownload] = await Promise.all([
      sessionPage.waitForEvent('download'),
      savedDownloadButton(documentRow).click(),
    ])
    expect(documentDownload.suggestedFilename()).toBe('tallennettu.docx')
    expect(signedUrlRequests).toHaveLength(2)
    await sessionPage.keyboard.press('Escape')

    // Liitteen poisto vapauttaa sen kopion
    await imageRow.getByRole('button', { name: 'Poista liite' }).click()
    await sessionPage.getByRole('button', { name: 'Vahvista poisto' }).click()
    await expect
      .poll(() => isObjectUrlReleased(sessionPage, previewUrl))
      .toBe(true)

    await sessionPage.close()
  })

  test('tallennetun liitteen kopio vapautetaan, kun istunto päättyy', async ({
    browser,
  }) => {
    const sessionPage = await browser.newPage()
    const applicationKey = await submitApplicationWithSession(sessionPage)
    await openApplicationWithSavedAttachments(sessionPage, applicationKey)
    const imageRow = savedAttachmentRow(sessionPage, 'tallennettu.png')

    const [previewTab] = await Promise.all([
      sessionPage.context().waitForEvent('page'),
      savedPreviewButton(imageRow).click(),
    ])
    await expect.poll(() => previewTab.url()).toMatch(/^blob:/)
    const previewUrl = previewTab.url()
    await previewTab.close()

    // Istunto tarkistetaan, kun hakija palaa välilehdelle, ja päättynyt istunto
    // huomataan heti
    await sessionPage.route('**/hakemus/auth/session', (route) =>
      route.fulfill({ json: { 'logged-in': false } })
    )
    const sessionCheck = sessionPage.waitForRequest(isSessionRequest)
    await sessionPage.evaluate(() =>
      document.dispatchEvent(new Event('visibilitychange'))
    )
    await sessionCheck
    await expect(savedDownloadButton(imageRow)).toHaveCount(0)
    await expect
      .poll(() => isObjectUrlReleased(sessionPage, previewUrl))
      .toBe(true)

    await sessionPage.close()
  })

  test('tallennetun liitteen avauksen epäonnistumisesta näytetään virhe', async ({
    browser,
  }) => {
    const sessionPage = await browser.newPage()
    const applicationKey = await submitApplicationWithSession(sessionPage)
    await openApplicationWithSavedAttachments(sessionPage, applicationKey)
    await sessionPage.unroute('**/hakemus/api/files/*/signed-download**')
    await sessionPage.route(
      '**/hakemus/api/files/*/signed-download**',
      (route) =>
        route.fulfill({ status: 404, json: { error: 'No attachment found' } })
    )
    const imageRow = savedAttachmentRow(sessionPage, 'tallennettu.png')

    const [previewTab] = await Promise.all([
      sessionPage.context().waitForEvent('page'),
      savedPreviewButton(imageRow).click(),
    ])
    // Esikatselua varten avattu välilehti suljetaan
    await expect.poll(() => previewTab.isClosed()).toBe(true)
    await expect(imageRow.getByRole('alert')).toHaveText(
      'Liitteen avaaminen epäonnistui. Yritä uudelleen.'
    )

    await sessionPage.close()
  })

  // The session is polled every 5 minutes (oppija-session-polling-interval).
  // Each test opens its own page with a fake clock, so that the test can
  // fast forward the clock to the next poll.
  const openFormWithPolledSession = async (browser: Browser): Promise<Page> => {
    const formKey = requireValue(lomakkeenAvain, 'Missing form key')
    const pollingPage = await browser.newPage()
    await pollingPage.clock.install()
    await loginWithStrongAuth(pollingPage, getHakijanNakymanOsoite(formKey))
    // The home town is locked once the session has been fetched
    await expect(pollingPage.getByTestId('home-town-input')).toBeDisabled()
    return pollingPage
  }

  const isSessionRequest = (request: Request) =>
    request.method() === 'GET' &&
    request.url().includes('/hakemus/auth/session')

  test('pollaa tunnistautuneen hakijan session', async ({ browser }) => {
    const pollingPage = await openFormWithPolledSession(browser)

    const pollRequest = pollingPage.waitForRequest(isSessionRequest)
    await pollingPage.clock.fastForward('05:00')
    await pollRequest

    await pollingPage.close()
  })

  test('ei näytä hakijalle virhettä epäonnistuneesta session pollauksesta', async ({
    browser,
  }) => {
    const pollingPage = await openFormWithPolledSession(browser)
    await pollingPage.route('**/hakemus/auth/session', (route) =>
      route.fulfill({ status: 500, body: '' })
    )

    const handledFailure = pollingPage.waitForEvent('console', (message) =>
      message.text().includes('Oppija session refresh failed')
    )
    await pollingPage.clock.fastForward('05:00')
    await handledFailure

    await expect(pollingPage.getByTestId('error-display')).toHaveCount(0)
    await expect(getSubmitButton(pollingPage)).toBeVisible()

    await pollingPage.close()
  })
})
