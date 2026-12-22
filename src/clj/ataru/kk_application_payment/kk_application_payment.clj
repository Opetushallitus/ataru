(ns ataru.kk-application-payment.kk-application-payment
  "Logic related to kk application processing payments, AKA hakemusmaksu. The basic spec is that
   non-exempt non-EU/ETA/Swiss native applicants should be charged an application fee once per semester.
   NB! Semester is defined here by the start date of the actual first higher education semester,
   not the application date."
  (:require [ataru.cache.cache-service :as cache]
            [ataru.util.deadline-util :as deadline]
            [ataru.kk-application-payment.kk-application-payment-store :as store]
            [ataru.maksut.maksut-protocol :as maksut-protocol]
            [ataru.applications.application-store :as application-store]
            [ataru.forms.form-store :as form-store]
            [ataru.hakija.hakija-form-service :as hakija-form-service]
            [ataru.koodisto.koodisto :as koodisto]
            [ataru.koodisto.koodisto-codes :as codes]
            [ataru.attachment-deadline.attachment-deadline-protocol :as attachment-deadline]
            [ataru.person-service.person-service :as person-service]
            [ataru.tarjonta-service.tarjonta-protocol :as tarjonta]
            [ataru.util :as util]
            [clojure.string :as str]
            [taoensso.timbre :as log]
            [ataru.kk-application-payment.utils :as utils]
            [ataru.config.core :refer [config]]
            [ataru.log.audit-log :as audit-log]
            [ataru.time.format :as time-format]
            [ataru.time.coerce :as coerce]
            [ataru.time :as time]
            [ataru.component-data.kk-application-payment-module :as payment-module]
            [ataru.kk-application-payment.kk-application-payment-permit-check-inheritance :as permit-check-inheritance]
            [ataru.kk-application-payment.kk-application-payment-permit-check-store :as permit-check-store])
  (:import java.time.Instant))

(def default-time-format (time-format/with-zone (time-format/formatter "yyyy-MM-dd") (time/time-zone-for-id "Europe/Helsinki")))

(def kk-application-payment-origin "kkhakemusmaksu")
(def kk-application-payment-order-id-prefix "KKHA")

(def kk-application-payment-amount (get-in config [:kk-application-payments :processing-fee]))
(def kk-application-payment-due-days 7)

(def exemption-form-field-name
  "Unique id / field name for form field that indicates exemption from application fee"
  :kk-application-payment-option)

(def exemption-field-ok-values
  "Any of these values should be considered as exemption to payment"
  (set (map val payment-module/kk-application-payment-document-exempt-options)))

; Korkeakoulujen hakemusmaksu peritään EU-/ETA-alueen ulkopuolisilta hakijoilta kerran per opintojen aloituskausi (esimerkiksi syksy 2025).
; Tilalogiikka lyhyesti:
;
; 1. "not-required": hakemusmaksua ei vaadita. Tämä tila on ainoa, jonka yhteydessä asetetaan myös "reason"-tieto, ja sellainen tulee olla aina seuraavasti:
;    - "eu-citizen": hakija on Suomen, EU:n, ETA:n tai Sveitsin kansalainen
;    - "exemption-field": hakemukselta löytyy validi hakemusmaksusta vapautuksen syy, esimerkiksi oleskelulupa tai EU-passi
; 2. "awaiting": hakemus odottaa vaadittua hakemusmaksua: maksut-palveluun on luotu maksupyyntö hakemukselle ja "maksut-secret" on asetettu
; 3. "ok-by-proxy": hakemusmaksu on maksettu toisen saman aloituskauden hakemuksen yhteydessä
; 4. "paid": hakemusmaksu on maksettu onnistuneesti maksut-palvelussa
; 5. "overdue": hakemusmaksun eräpäivä maksut-palvelussa on ylitetty, eikä maksua voi enää suorittaa
;
; Huomaa, että "paid" ja "overdue"-tiloihin päästään vain "awaiting"-tilasta. Paid ja overdue ovat myös päätetiloja:
; kun hakemus on kerran maksettu tai sen eräpäivä on ylittynyt, maksun tila ei enää muutu automaattisesti.
;
; Kun maksu on tilassa "awaiting" tai "overdue", hakemuksen olemassaolo piilotetaan rajapintatasolla suurimmalta osalta muita palveluita.
; Muissa tiloissa olevat hakemukset näkyvät ulospäin normaalisti.

(def all-states
  {:not-required "not-required"
   :awaiting     "awaiting"
   :ok-by-proxy  "ok-by-proxy"
   :paid         "paid"
   :overdue      "overdue"})

(def all-reasons
  {:eu-citizen      "eu-citizen"
   :exemption-field "exemption-field"})

(def kk-application-payment-obligation-states
  {:unreviewed             "unreviewed"
   :reviewed               "reviewed"
   :in-migri-review        "in-migri-review"
   :exemption-not-verified "exemption-not-verified"})

(defn get-due-date-for-todays-payment []
  (let [time-now (time/now)
        due-date (time-format/unparse default-time-format
                                      (time/plus time-now
                                                 (time/days kk-application-payment-due-days))) ]
    (log/info "time now: " time-now)
    (log/info "result formatted finnish time: " due-date)
    due-date))

(defn parse-due-date
  "Convert due date timestamp retrieved from db to local date"
  [due-date]
    (time/local-date (time/year due-date) (time/month due-date) (time/day due-date)))

(defn maksut-reference->maksut-order-id
  "Maksut order id is in format KKHA1234 where 1234 is the unique component of application key/oid"
  [reference]
  (let [trim-zeroes (fn this [str] (if (clojure.string/starts-with? str "0")
                                     (this (subs str 1))
                                     str))
        aid (trim-zeroes (last (str/split reference #"[.]")))]
    (str kk-application-payment-order-id-prefix aid)))

(defn payment->maksut-reference
  "Maksut payment references for hakemusmaksu correspond to application id, like 1.2.246.562.8.00000000000022225700"
  [{:keys [application-key]}]
  application-key)

(defn- create-invoice-metadata
  [tarjonta-service application]
  (let [haku         (tarjonta/get-haku tarjonta-service (:haku application))
        name         (:name haku)
        alkamiskausi (first (str/split (:alkamiskausi haku) #"#"))
        alkamisvuosi (:alkamisvuosi haku)]
    {:haku-name    name
     :alkamiskausi alkamiskausi
     :alkamisvuosi alkamisvuosi}))

(defn generate-invoicing-data
  [tarjonta-service payment application]
  (let [get-field  (fn [key] (->> (:answers application)
                                  (filter #(= key (:key %)))
                                  (map :value)
                                  first))]
    {:reference       (payment->maksut-reference payment)
     :origin          kk-application-payment-origin
     :amount          (str kk-application-payment-amount)
     :due-days        kk-application-payment-due-days
     :extend-deadline true ; Whenever the status is set back to awaiting, the deadline is reset to due-days from now
     :first-name      (get-field "first-name")
     :last-name       (get-field "last-name")
     :email           (get-field "email")
     :metadata        (create-invoice-metadata tarjonta-service application)}))

(defn- validate-payment-data
  [{:keys [application-key state]}]
  (and (contains? (set (vals all-states)) state)
       (not-empty application-key)))

(defn- set-payment-state
  [{:keys [state application-key] :as payment-data}]
  (when (get-in config [:kk-application-payments :enabled?])
    (if (validate-payment-data payment-data)
      (let [payment (store/create-or-update-kk-application-payment! payment-data)]
        (log/info
          (str "Set kk application payment state of application " application-key " to " state))
        payment)
      (throw (ex-info "Parameter validation failed while setting kk application payment state"
                      {:application-key application-key :state state})))))

(defn mark-reminder-sent
  [application-key]
  (when (get-in config [:kk-application-payments :enabled?])
    (let [count (store/mark-reminder-sent! application-key)]
      (if (= count 1)
        (log/info (str "Set kk application payment reminder e-mail sent for application " application-key))
        (throw (ex-info "Could not set kk application payment reminder e-mail sent for application"
                        {:application-key application-key :updated-rows count}))))))

(defn set-maksut-secret
  [application-key maksut-secret]
  (when (get-in config [:kk-application-payments :enabled?])
    (let [count (store/update-maksut-secret! application-key maksut-secret)]
      (if (= count 1)
        (log/info (str "Set kk application payment maksut secret for application " application-key))
        (throw (ex-info "Could not set maksut secret for kk application payment"
                        {:application-key application-key :maksut-secret maksut-secret :updated-rows count}))))))

(defn get-raw-payments
  [application-keys]
  (if (not-empty application-keys)
    (store/get-kk-application-payments application-keys)
    []))

(defn get-raw-payment-history
  [application-keys]
  (if (not-empty application-keys)
    (store/get-kk-application-payments-history application-keys)
    []))

(defn- build-payment-data
  [state-data]
  (merge
    {:application-key      nil
     :state                nil
     :reason               nil
     :due-date             nil
     :total-sum            nil
     :maksut-secret        nil
     :required-at          nil
     :notification-sent-at nil
     :approved-at          nil}
    state-data))

(defn set-application-fee-required
  "Sets kk processing fee required for the application."
  [application-key _]
  (set-payment-state
    (build-payment-data {:application-key application-key
                         :state          (:awaiting all-states)
                         :due-date       (get-due-date-for-todays-payment)
                         :total-sum      kk-application-payment-amount
                         :required-at    "now()"})))

(defn- set-application-fee-not-required
  [application-key reason previous-state]
  (set-payment-state
    (build-payment-data {:application-key application-key
                         :state          (:not-required all-states)
                         :reason         reason
                         ; Let's not store required timestamp separately if the application is directly approved
                         :required-at    (:required-at previous-state)
                         :approved-at    "now()"})))

(defn set-application-fee-not-required-for-eta-citizen
  "Sets kk processing fee not required for the application due to person being EU/ETA/Switzerland citizen."
  [application-key previous-state]
  (set-application-fee-not-required application-key (:eu-citizen all-reasons) previous-state))

(defn set-application-fee-not-required-for-exemption
  "Sets kk processing fee not required for the application due to exemption in application data."
  [application-key previous-state]
  (set-application-fee-not-required application-key (:exemption-field all-reasons) previous-state))

(defn set-application-fee-paid
  "Sets kk processing fee paid for the application."
  [application-key previous-state]
  (set-payment-state
    (build-payment-data {:application-key       application-key
                         :approved-at          "now()"
                         :state                (:paid all-states)
                         :reason               (:reason previous-state)
                         :due-date             (:due-date previous-state)
                         :total-sum            (:total-sum previous-state)
                         :maksut-secret        (:maksut-secret previous-state)
                         :required-at          (:required-at previous-state)
                         :notification-sent-at (:notification-sent-at previous-state)})))

(defn set-application-fee-ok-by-proxy
  "Sets kk processing fee paid via another application."
  [application-key previous-state]
  (set-payment-state
    (build-payment-data {:application-key application-key
                         :state          (:ok-by-proxy all-states)
                         :required-at    (or (:required-at previous-state) "now()")
                         :approved-at    "now()"})))

(defn set-application-fee-overdue
  "Sets kk processing fee overdue for the target term."
  [application-key previous-state]
  (set-payment-state
    (build-payment-data {:application-key       application-key
                         :state                (:overdue all-states)
                         :due-date             (:due-date previous-state)
                         :total-sum            (:total-sum previous-state)
                         :maksut-secret        (:maksut-secret previous-state)
                         :required-at          (:required-at previous-state)
                         :notification-sent-at (:notification-sent-at previous-state)})))

(defn- haku-valid-for-kk-payments?
  [haku]
  (:maksullinen-kk-haku? haku))

(defn eta-equivalent-country-codes
  "Country codes of ETA (European Economic Area) members (including EU members) and countries with
   applicable bilateral agreements (currently only Switzerland). Throws if the codes are not available, with
   error-data as the ex-data."
  [koodisto-cache error-data]
  (let [eta-area           (->> (koodisto/get-koodisto-options koodisto-cache "valtioryhmat" 1 false)
                                (filter #(= "ETA" (:value %)))
                                (first))
        swiss-country-code "756"
        eta-country-codes  (set (map :value (:within eta-area)))]
    (when (empty? eta-country-codes)
      (throw (ex-info "Could not fetch country codes for ETA area" error-data)))
    (conj eta-country-codes swiss-country-code)))

(defn- is-eta-equivalent-citizen?
  "Citizens of ETA (European Economic Area) members (including EU members) and countries with
   applicable bilateral agreements (currently only Switzerland) are exempt from the application
   payment. They need to be yksilöity with either VTJ or eIDAS for the nationality to count."
  [koodisto-cache person]
  (let [vahvasti-yksiloity?  (or (:yksiloityVTJ person)
                                 (:yksiloityEidas person))
        exempt-country-codes (eta-equivalent-country-codes koodisto-cache {:person-oid (:oidHenkilo person)})]
    (and vahvasti-yksiloity?
         (some #(contains? exempt-country-codes (:kansalaisuusKoodi %)) (:kansalaisuus person)))))

(defn- is-finnish-citizen? [person]
  (some #(contains? codes/finland-equivalent-country-codes (:kansalaisuusKoodi %)) (:kansalaisuus person)))

(defn- time-is-before-some-attachment-deadlines?
  [attachment-deadline-service application-submitted haku now]
  (let [hakuajat             (if-let [hakuajat (:hakuajat haku)]
                               hakuajat
                               [{:end (coerce/from-long (get-in haku [:hakuaika :end]))}])
        ; Hakuaika without an end time (jatkuva haku) has no common deadline for all applications,
        ; so the attachment deadline is calculated from application submission time regardless of haku settings.
        attachment-deadlines (map
                               #(if (some? (:end %))
                                  (attachment-deadline/attachment-deadline-for-hakuaika attachment-deadline-service application-submitted haku %)
                                  (attachment-deadline/per-application-attachment-deadline attachment-deadline-service application-submitted haku))
                               hakuajat)]
    (boolean
      (some #(not (time/before? % now)) attachment-deadlines))))

(defn kk-application-payment-obligation-reviewed?
  [application hakukohde]
  (payment-module/payment-obligation-reviewed?
    (cond->> (:application-hakukohde-reviews application)
             (some? hakukohde) (filter #(= hakukohde (:hakukohde %))))))

(defn- keep-if-deadline-passed
  [attachment-deadline-service field-deadlines form haku now application review]
  (let [id             (:attachment-key review)
        field-deadline (get-in field-deadlines [id :deadline])
        field          (get (util/form-fields-by-id form) (keyword id))
        passed?        (cond
                         (some? field-deadline)
                         (time/after? now field-deadline)
                         (deadline/custom-deadline field)
                         (deadline/custom-deadline-passed? now field)
                         :else
                         (not (time-is-before-some-attachment-deadlines? attachment-deadline-service (:submitted application) haku now)))]
    (when passed?
      review)))

(defn- get-payment-related-attachment-reviews
  [application-key states]
  (->> (application-store/get-application-attachment-reviews application-key false)
       (filter (fn [review]
                 (and (contains? payment-module/kk-application-payment-exempt-attachment-keys (:attachment-key review))
                      (contains? states (:state review)))))))

(defn get-invalid-attachment-reviews
  "Returns (kk-application-payment related) attachment reviews for those fields that are (still) in missing or incomplete state."
  [application-key]
  (get-payment-related-attachment-reviews application-key payment-module/kk-application-payment-invalid-attachment-states))

(defn get-invalid-or-not-checked-attachment-reviews
  "Returns (kk-application-payment related) attachment reviews for those fields that are (still) in missing or incomplete state."
  [application-key]
  (get-payment-related-attachment-reviews application-key
                                          (conj payment-module/kk-application-payment-invalid-attachment-states "not-checked")))

(defn get-not-checked-attachment-reviews
  "Returns not checked (kk-application-payment related) attachment reviews."
  [application-key]
  (get-payment-related-attachment-reviews application-key #{"not-checked"}))

(defn get-incomplete-attachment-reviews
  "Returns reviews for those fields that are (still) in missing or incomplete state."
  [application-key]
  (get-payment-related-attachment-reviews application-key #{"incomplete-attachment"}))

(defn attachment-deadline-passed?
  [{:keys [attachment-deadline-service tarjonta-service form-by-id-cache koodisto-cache
           organization-service ohjausparametrit-service hakukohderyhma-settings-cache]} application field-reviews]
  (let [now             (time/now)
        haku-oid        (:haku application)
        haku            (tarjonta/get-haku tarjonta-service haku-oid)
        field-deadlines (->> (:key application)
                             (attachment-deadline/get-field-deadlines attachment-deadline-service)
                             (map #(dissoc % :last-modified))
                             (util/group-by-first :field-id))
        in-processing?  (util/application-in-processing? (:application-hakukohde-reviews application))
        form            (cond
                          (some? (:haku application))
                          (hakija-form-service/fetch-form-by-haku-oid
                            form-by-id-cache tarjonta-service koodisto-cache organization-service
                            ohjausparametrit-service hakukohderyhma-settings-cache (:haku application)
                            in-processing? field-deadlines [:virkailija] false false attachment-deadline-service
                            (:submitted application))
                          (some? (:form application))
                          (hakija-form-service/fetch-form-by-key
                            (->> application
                                 :form
                                 form-store/fetch-by-id
                                 :key) [:virkailija] form-by-id-cache koodisto-cache nil in-processing?
                           field-deadlines attachment-deadline-service (:submitted application) nil))]
    (seq (remove
           nil? (map (partial keep-if-deadline-passed
                              attachment-deadline-service field-deadlines form haku now application)
                     field-reviews)))))

(defn- includes-fields-with-passed-deadlines?
  "Returns true when one or more of the fields in the input reviews have their deadlines passed / overdue or application payment obligation has been reviewed"
  [job-runner application field-reviews]
  (let [deadline-passed? (attachment-deadline-passed? job-runner application field-reviews)
        payment-obligation-reviewed? (kk-application-payment-obligation-reviewed? application nil)]
    (if (or deadline-passed?
            payment-obligation-reviewed?)
      (do
        (log/info "Application" (:key application)
                  "has passed kk application deadlines for invalid attachments: deadline-passed?" deadline-passed?
                  "payment-obligation-reviewed?" payment-obligation-reviewed?)
        true)
      (log/info "Application" (:key application) "has not passed kk application deadlines"))))

(defn get-kk-application-payment-obligation-reviews
  "Returns kk-application-payment-obligation reviews for application."
  [application-key]
  (->> (application-store/get-application-hakukohde-reviews application-key)
       (filter (fn [review]
                 (= "kk-application-payment-obligation" (:requirement review))))))

(defn- inherited-missing-attachment-keys
  "Dokumenttivaihtoehdon liitteet, joita hakija ei ole toimittanut, kun hakemus on perinyt tarkistuksen ilman
   oleskelulupaliitettä, tarkistuksessa hakija on todettu ei-maksuvelvolliseksi ja maksuvelvollisuus on tarkastettu.
   Muille hakemuksille nil."
  [application]
  (let [answers (util/application-answers-by-key application)
        option  (:value (exemption-form-field-name answers))]
    (when-let [attachment-key (get payment-module/kk-application-payment-residence-permit-attachment-key-by-option
                                   option)]
      (when-not (permit-check-inheritance/delivered? answers attachment-key)
        (let [check (permit-check-store/get-permit-check (:key application) attachment-key)]
          (when (and (some? (:inherited-from-application-key check))
                     (permit-check-inheritance/not-obligated? check)
                     (kk-application-payment-obligation-reviewed? application nil))
            (->> (get payment-module/kk-application-payment-attachment-keys-by-option option)
                 (remove (partial permit-check-inheritance/delivered? answers))
                 set)))))))

(defn- attachments-invalid-and-deadline-passed?
  "Jos hakemuksen maksuun liittyvät liitteet on merkitty puuttuviksi tai virheellisiksi ja liitteiden määräaika on
   mennyt, hakija ei ole vapautettu hakemuksen perusteella, vaikka vapautuskysymykseen olisi vastattu niin.

   Hakemuksella, joka on perinyt tarkistuksen ilman oleskelulupaliitettä (ks. inherited-missing-attachment-keys),
   toimittamatta jääneitä liitteitä ei tarvita. Hakemuksen muut virheelliset liitteet huomioidaan kuten ennenkin."
  [job-runner application]
  (if-let [reviews (seq (get-invalid-attachment-reviews (:key application)))]
    (let [attachment-keys (when (some #(= "attachment-missing" (:state %)) reviews)
                            (inherited-missing-attachment-keys application))
          other-reviews   (remove #(and (= "attachment-missing" (:state %))
                                        (contains? attachment-keys (:attachment-key %)))
                                  reviews)]
      (if (seq other-reviews)
        (includes-fields-with-passed-deadlines? job-runner application other-reviews)
        (log/info "Missing attachments of application" (:key application)
                  "are not needed due to the inherited check")))
    (log/info "No invalid attachment reviews found for application" (:key application))))

(defn- exemption-in-application?
  [job-runner application]
  (let [answers (util/application-answers-by-key application)]
    (when-let [exemption-answer (exemption-form-field-name answers)]
      (let [exempt-due-to-field? (contains? exemption-field-ok-values (:value exemption-answer))
            attachements-invalid-and-dl-passed?
            (attachments-invalid-and-deadline-passed? job-runner application)
            exempt? (and exempt-due-to-field?
                         (not attachements-invalid-and-dl-passed?))]
        (when exempt?
          (log/info "Application key" (:key application)
                    "(person oid)" (:person-oid application)
                    "is exempt: exempt-due-to-field?" exempt-due-to-field?
                    "answer" exemption-answer
                    "attachements-invalid-and-dl-passed?" attachements-invalid-and-dl-passed?))
        exempt?))))

(defn hakukohteet-with-obligation-review-to-reset
  "Hakukohteet, joiden tarkastettu maksuvelvollisuus pitää tarkastaa uudelleen, koska hakija on toimittanut uuden
   maksuun liittyvän liitteen tarkastuksen jälkeen ja ennen liitteiden määräaikaa."
  [job-runner application]
  (let [application-key       (:key application)
        not-checked-reviews   (group-by :hakukohde (get-not-checked-attachment-reviews application-key))
        obligation-reviews    (group-by :hakukohde (get-kk-application-payment-obligation-reviews application-key))
        deadline-passed?      (delay (attachment-deadline-passed?
                                       job-runner
                                       (dissoc application :application-hakukohde-reviews)
                                       (seq (get-invalid-or-not-checked-attachment-reviews application-key))))]
    (filterv (fn [hakukohde]
               (let [reviews            (get obligation-reviews hakukohde)
                     latest-review-time (->> reviews (map :modified-time) sort last)]
                 (and (kk-application-payment-obligation-reviewed? {:application-hakukohde-reviews reviews} hakukohde)
                      (some? latest-review-time)
                      (some #(.isAfter % latest-review-time)
                            (map :modified-time (get not-checked-reviews hakukohde)))
                      (not @deadline-passed?))))
             (keys not-checked-reviews))))

(defn- permit-check-payment-obligation
  "Virkailijan hakijan dokumenttivaihtoehdon oleskelulupaliitteelle tekemän tarkistuksen mukainen maksuvelvollisuus:
   :not-obligated, :obligated tai nil, kun tarkastus ei ohita liitemerkintöjä (ks.
   payment-module/permit-check-decides-payment-obligation?)."
  [application]
  (when-let [attachment-key (and (kk-application-payment-obligation-reviewed? application nil) ; ei turhaa kyselyä
                                 (->> (util/application-answers-by-key application)
                                      exemption-form-field-name
                                      :value
                                      (get payment-module/kk-application-payment-residence-permit-attachment-key-by-option)))]
    (let [check (permit-check-store/get-permit-check (:key application) attachment-key)]
      (when (payment-module/permit-check-decides-payment-obligation? check (:application-hakukohde-reviews application))
        (if (= "not-obligated" (:payment-obligation-basis check))
          :not-obligated
          :obligated)))))

(defn- with-obligation-reviews-reset
  [application hakukohteet]
  (let [hakukohteet (set hakukohteet)]
    (update application :application-hakukohde-reviews
            (partial map #(cond-> %
                            (and (= "kk-application-payment-obligation" (:requirement %))
                                 (contains? hakukohteet (:hakukohde %)))
                            (assoc :state "unreviewed"))))))

(defn not-required-application-keys
  [payments]
  (->> payments
       (filter #(= (:not-required all-states) (:state %)))
       (map :application-key)
       set))

(defn- payment-final?
  "Maksut, jotka eivät voi enää muuttua, koska ne on maksettu, ne ovat erääntyneet tai niitä ei vaadita
   kansalaisuuden perusteella."
  [payment]
  (or (contains? #{(:paid all-states) (:overdue all-states)} (:state payment))
      (and (= (:not-required all-states) (:state payment))
           (= (:eu-citizen all-reasons) (:reason payment)))))

(defn- permit-check-state
  "Virkailijan oleskelulupatarkistuksen mukainen maksuvelvollisuus (ks. permit-check-payment-obligation) ja
   maksuvelvollisuuden ollessa kyseessä hakukohteet, joiden merkinnän uusi liite nollaa. Lopullisia maksuja (ks.
   payment-final?) ei tarkasteta uudelleen."
  [job-runner application payment]
  (let [obligation (permit-check-payment-obligation application)]
    {:obligation           obligation
     :hakukohteet-to-reset (when (and (= :obligated obligation)
                                      (not (payment-final? payment)))
                             (seq (hakukohteet-with-obligation-review-to-reset job-runner application)))}))

(defn- exempt?
  "Virkailijan oleskelulupatarkistuksen mukainen maksuvelvollisuus ohittaa hakemuksella ilmoitetun vapautuksen ja
   liitteiden tilan. Kun uusi liite nollaa maksuvelvolliseksi toteavan merkinnän myöhemmin samassa ajossa, vapautus
   määritetään kuin merkintä olisi jo nollattu, jotta laskua ei lähetetä ennen nollausta."
  [job-runner {:keys [application permit-check-state]}]
  (let [log-exempt (fn [result]
                     (log/info "Application key" (:key application) "(person oid)" (:person-oid application)
                               "exempt?" result "by virkailija's residence permit check")
                     result)]
    (case (:obligation permit-check-state)
      :not-obligated
      (log-exempt true)

      :obligated
      (if-let [hakukohteet-to-reset (:hakukohteet-to-reset permit-check-state)]
        (do
          (log/info "Application key" (:key application) "(person oid)" (:person-oid application)
                    "exemption determined as if the payment obligation review was reset for hakukohteet"
                    hakukohteet-to-reset)
          (exemption-in-application? job-runner (with-obligation-reviews-reset application hakukohteet-to-reset)))
        (log-exempt false))

      (exemption-in-application? job-runner application))))

(defn- get-haut-with-tarjonta-data
  [get-haut-cache tarjonta-service]
  (->> (cache/get-from get-haut-cache :haut)
       (map :haku)
       distinct
       (keep #(tarjonta/get-haku tarjonta-service %))))

(defn- get-haut-for-start-term-and-year
  "Get hakus according to study start term and year. Only for internal use, does not do authorization."
  [get-haut-cache tarjonta-service start-term start-year]
  (->> (get-haut-with-tarjonta-data get-haut-cache tarjonta-service)
       (filter #(and (= start-year (:alkamisvuosi %))
                     (str/starts-with? (:alkamiskausi %) start-term)))))

(defn filter-haut-for-update
  "filter haut that should have their kk payment status checked and updated at call time"
  [hakus]
  (let [valid-hakus (filter haku-valid-for-kk-payments? hakus)
        active-hakus (filter utils/haku-active-for-updating valid-hakus)]
    active-hakus))

(defn get-haut-for-update
  "Get hakus that should have their kk payment status checked and updated at call time."
  [get-haut-cache tarjonta-service]
  (let [hakus (get-haut-with-tarjonta-data get-haut-cache tarjonta-service)
        active-hakus (filter-haut-for-update hakus)]
    (log/info "Found" (count active-hakus) "active hakus for kk payment status updates")
    active-hakus))

(defn get-valid-payment-info-for-application-key
  "Return person and term data for an application id or key when application's haku is valid for updates"
  [tarjonta-service application-key]
  (let [latest-application (application-store/get-latest-application-by-key application-key)
        haku-oid           (:haku latest-application)
        person-oid         (:person-oid latest-application)
        haku               (when haku-oid (tarjonta/get-haku tarjonta-service haku-oid))
        valid-haku?        (when haku (haku-valid-for-kk-payments? haku))]
    (when valid-haku?
      [person-oid (:alkamiskausi haku) (:alkamisvuosi haku)])))

(defn get-valid-payment-info-for-application-id
  [tarjonta-service application-id]
  (let [application (application-store/get-application application-id)
        application-key (:key application)]
    (get-valid-payment-info-for-application-key tarjonta-service application-key)))

(defn- get-valid-haku-oids
  [get-haut-cache tarjonta-service term year]
  (->> (get-haut-for-start-term-and-year get-haut-cache tarjonta-service term year)
       (filter haku-valid-for-kk-payments?)
       (map :oid)))

(defn- set-payment
  [exempt-keys desired-state state-change-fn {:keys [application payment]}]
  (let [current-state                       (:state payment)
        current-reason                      (:reason payment)
        application-key                     (:key application)
        person-oid                          (:person-oid application)
        [new-state new-state-fn new-reason] (if (= desired-state (:not-required all-states)) ; If desired state is not-required anyway, don't check for exemptions.
                                              [desired-state state-change-fn (:eu-citizen all-reasons)]
                                              (if (contains? exempt-keys application-key) ; Exemptions only apply to individual applications
                                                [(:not-required all-states) set-application-fee-not-required-for-exemption (:exemption-field all-reasons)]
                                                [desired-state state-change-fn nil]))
        reason-unchanged?                   (or (not= new-state (:not-required all-states))
                                                 (= current-reason new-reason))]
    (cond
      (and (= current-state new-state) reason-unchanged?)
      (log/info "Application" application-key "with person-oid" person-oid "already has kk payment status" current-state
                "not changing kk application payment state")

      (= current-state (:paid all-states))
      (log/info "Application" application-key "with person-oid" person-oid
                "already has payment paid, not changing kk application payment state")

      ; N.B. even if you pay an another application, if a previous application is overdue, the state must not change.
      (= current-state (:overdue all-states))
      (log/info "Application" application-key "with person-oid" person-oid
                "is already overdue, not changing kk application payment state")

      :else
      (do
       (log/info "Changing kk application payment state for application" application-key
                 "with person-oid" person-oid "to" new-state
                 (when (and (= current-state new-state) (not reason-unchanged?))
                   (str "(reason changing from " current-reason " to " new-reason ")")))
       (new-state-fn (:key application) payment)))))

(defn- update-payments-for-applications
  [applications-payments exempt-keys is-eta-citizen? has-existing-payment?]
  (let [map-payments (fn [new-state state-change-fn]
                       (doall
                         (remove nil? (map #(set-payment exempt-keys new-state state-change-fn %) applications-payments))))]
    (cond
      is-eta-citizen?       (map-payments (:not-required all-states) set-application-fee-not-required-for-eta-citizen)
      has-existing-payment? (map-payments (:ok-by-proxy all-states) set-application-fee-ok-by-proxy)
      :else                 (map-payments (:awaiting all-states) set-application-fee-required))))

(defn update-payments-for-person-term-and-year
  "- Determines and sets new payment status for all person's applications on given starting term
     according to their personal data, possible OID linkings and their applications.
   - Does not poll payments, they should be updated separately.
   - Does not send notification e-mails.
   Returns the person, the applications with their payments before the update (:existing-payments), the changed
   payments (:modified-payments) and the time the payment obligation review resets were decided at
   (:resets-decided-at) for further processing. Empty when the person has no applications and nil when kk
   application payments are disabled."
  [{:keys [person-service tarjonta-service koodisto-cache get-haut-cache audit-logger] :as job-runner} person-oid term year]
  (let [valid-haku-oids    (get-valid-haku-oids get-haut-cache tarjonta-service term year)
        linked-oids        (get (person-service/linked-oids person-service [person-oid]) person-oid)
        master-oid         (:master-oid linked-oids)
        person             (person-service/get-person person-service master-oid)
        aliases            (into [] (conj (:linked-oids linked-oids) (:master-oid linked-oids) person-oid))
        fetch-applications #(when (and (not-empty aliases) (not-empty valid-haku-oids))
                              (application-store/get-latest-applications-for-kk-payment-processing
                                aliases valid-haku-oids))
        [applications
         payments]         (when (get-in config [:kk-application-payments :enabled?])
                             (let [applications (fetch-applications)
                                   ; Periytyminen ei muuta maksuja
                                   payments     (get-raw-payments (map :key applications))]
                               ; Maksut määritetään periytyneiden tarkistusten ja merkintöjen perusteella.
                               ; Periytymisen voi kytkeä pois päältä, jolloin aiemmin periytyneet tarkistukset
                               ; vaikuttavat yhä maksuihin.
                               [(if (and (get-in config [:kk-application-payments :permit-check-inheritance-enabled?])
                                         (seq (permit-check-inheritance/inherit-permit-checks!
                                                audit-logger
                                                applications
                                                (->> payments (filter payment-final?) (map :application-key) set)
                                                (not-required-application-keys payments))))
                                  (fetch-applications)
                                  applications)
                                payments]))]
    (when (get-in config [:kk-application-payments :enabled?])
      (if (= 0 (count applications))
        (do
          (log/info "Not updating kk payment status for person" person-oid "term" term "year" year
                    "with all person aliases" aliases "because no matching applications were found.")
          {})
        (do
          (log/info "Updating kk payment status for person" person-oid "term" term "year" year
                    "with all person aliases" aliases "and application keys" (map :key applications))
          (let [payment-by-application (into {}
                                             (map (fn [payment] [(:application-key payment) payment]))
                                             payments)
                ; Nollauspäätösten aloittamisen jälkeen tallennetut tarkistukset säilytetään, koska niissä on voitu jo
                ; huomioida uusi liite. Aikaa verrataan tietokannan asettamaan muokkausaikaan, joten se otetaan
                ; järjestelmän kellosta eikä ataru.time-nimiavaruudesta.
                resets-decided-at      (Instant/now)
                applications-payments  (mapv (fn [application]
                                               (let [payment (get payment-by-application (:key application))]
                                                 {:application        application
                                                  :payment            payment
                                                  :permit-check-state (permit-check-state job-runner application payment)}))
                                             applications)
                payment-state-set      (->> (vals payment-by-application) (map :state) set)
                exempt-keys            (set (map (comp :key :application)
                                                 (filter (partial exempt? job-runner) applications-payments)))
                is-finnish-citizen?    (is-finnish-citizen? person)
                is-eta-citizen?        (is-eta-equivalent-citizen? koodisto-cache person)
                has-existing-payment?  (contains? payment-state-set (:paid all-states))]
            (log/info "Updating application level kk application payment status for person" person-oid "term" term "year" year
                      "is-finnish-citizen?" (boolean is-finnish-citizen?)
                      "is-eta-citizen?" (boolean is-eta-citizen?)
                      "has-existing-payment?" (boolean has-existing-payment?))
            {:person            person
             :existing-payments applications-payments
             :resets-decided-at resets-decided-at
             :modified-payments (update-payments-for-applications
                                  applications-payments exempt-keys (or is-finnish-citizen? is-eta-citizen?) has-existing-payment?)}))))))

(defn get-kk-payment-state
  "Returns higher education application fee related info to single application.
  If return-payment-events is truthy, also returns specific processing events."
  [application return-payment-events]
  (let [key-filter [:application-key :state :reason :due-date :total-sum
                    :created-at :modified-at :required-at :reminder-sent-at :approved-at]
        payment (first (get-raw-payments [(:key application)]))
        history (when return-payment-events (get-raw-payment-history [(:key application)]))]
    (cond-> {}
            payment (assoc :payment
                           (select-keys payment key-filter))
            history (assoc :history
                           (map #(select-keys % key-filter)
                                history)))))

(defn get-kk-payment-states
  "Returns higher education application fee related info to application list."
  ([applications application-key-field]
   (let [application-keys   (map application-key-field applications)
         payments           (get-raw-payments application-keys)]
     (into {}
           (map #(vector (:application-key %) %) payments))))
  ([applications]
   (get-kk-payment-states applications :key)))

(defn bulk-change-overdue-payment-state
  "Corrects payment states in bulk for overdue (or awaiting) applications.
  Supported transitions:
    - 'not-required' with reason 'eu-citizen' or 'exemption-field': deletes invoices from maksut
      (also updates the reason field if the key is already in not-required state)
    - 'ok-by-proxy': force-invalidates invoices in maksut
    - 'awaiting' with due-date: updates due date in ataru and maksut

  Keys in the correct target state may still be updated (e.g. reason change for not-required).
  The returned :updated list contains the application keys actually changed; :skipped contains the rest.

  WARNING: The DB write and the maksut HTTP call are not atomic. If the HTTP call fails after
  the DB write has committed, an exception is thrown with the actually-updated keys so that
  an operator can manually compensate in maksut."
  [maksut-service application-keys state reason due-date session audit-logger]
  (if-not (get-in config [:kk-application-payments :enabled?])
    {:updated [] :skipped []}
    (do
      (when (empty? application-keys)
        (throw (ex-info "application-keys must not be empty" {})))
      (let [valid-states  #{(:not-required all-states) (:ok-by-proxy all-states) (:awaiting all-states)}
            valid-reasons #{(:eu-citizen all-reasons) (:exemption-field all-reasons)}
            reason (if (= state (:not-required all-states))
                         reason
                         nil)]
        (when-not (contains? valid-states state)
          (throw (ex-info "Invalid target state for bulk correction"
                          {:state state :valid-states valid-states})))
        (when (and (= state (:not-required all-states))
                   (not (contains? valid-reasons reason)))
          (throw (ex-info "Invalid reason for not-required state"
                          {:reason reason :valid-reasons valid-reasons})))
        (when (and (= state (:awaiting all-states)) (nil? due-date))
          (throw (ex-info "due-date is required for awaiting state" {:state state})))
        (log/info "Bulk payment state correction starting: requested" (count application-keys)
                  "keys, target state" state (when reason (str "reason=" reason)) (when due-date (str "due-date=" due-date))
                  "| keys:" application-keys)
        (let [{:keys [db-fn log-action maksut-fn log-value]}
              (case state
                "not-required" {:db-fn      #(store/bulk-correct-not-required! application-keys reason)
                                :log-action "delete-laskut"
                                :log-value  {:state state :reason reason}
                                :maksut-fn  #(maksut-protocol/delete-laskut maksut-service %)}
                "ok-by-proxy"  {:db-fn      #(store/bulk-correct-ok-by-proxy! application-keys)
                                :log-action "force-invalidate-laskut"
                                :log-value  {:state state}
                                :maksut-fn  #(maksut-protocol/force-invalidate-laskut maksut-service %)}
                "awaiting"     {:db-fn      #(store/bulk-correct-awaiting! application-keys due-date)
                                :log-action "update-laskut-due-date"
                                :log-value  {:state state :due-date due-date}
                                :maksut-fn  #(maksut-protocol/update-laskut-due-date maksut-service % due-date)})
              updated-keys (db-fn)
              skipped-keys (vec (remove (set updated-keys) application-keys))]
          (log/info "DB write complete: updated" (count updated-keys) "of" (count application-keys) "keys"
                    "| updated:" updated-keys
                    (when (seq skipped-keys) (str "| skipped (wrong state): " skipped-keys)))
          (doseq [key updated-keys]
            (audit-log/log audit-logger
                           {:new       log-value
                            :id        {:applicationOid key}
                            :session   session
                            :operation audit-log/operation-modify}))
          (when (seq updated-keys)
            (log/info "Calling maksut" log-action "for" (count updated-keys) "keys:" updated-keys)
            (try
              (maksut-fn updated-keys)
              (log/info "Maksut" log-action "succeeded for keys:" updated-keys)
              (catch Exception e
                (log/error e "Maksut" log-action "FAILED after DB write"
                           "- manual reconciliation required in maksut for keys:" updated-keys)
                (throw (ex-info "Maksut call failed after DB write; manual reconciliation required"
                                {:updated-in-db updated-keys :state state :maksut-action log-action} e)))))
          {:updated updated-keys
           :skipped skipped-keys})))))

(defn remove-kk-applications-with-unapproved-payments
  "Filters out applications that have payment info but yet been approved (paid, exempted) for their respective admissions.
   Returns applications that either have no payment info or have been approved."
  [applications application-key-field]
  (let [payments (get-kk-payment-states applications application-key-field)
        approved-filter-fn (fn [application]
                             (let [payment (get payments (application-key-field application))]
                               (or
                                 (nil? payment)
                                 (some? (:approved-at payment)))))]
    (filter approved-filter-fn applications)))
