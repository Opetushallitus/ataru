(ns ataru.applications.application-service
  (:require
    [ataru.application.application-states :as application-states]
    [ataru.applications.automatic-eligibility :as automatic-eligibility]
    [ataru.applications.application-access-control :as aac]
    [ataru.applications.application-store :as application-store]
    [ataru.applications.attachment-review-synchroniser :as attachment-review-synchroniser]
    [ataru.applications.application-util :as application-util]
    [ataru.applications.excel-export :as excel]
    [ataru.component-data.kk-application-payment-module :refer [kk-application-payment-choice-key kk-application-payment-residence-permit-attachment-key-by-option]]
    [ataru.config.core :refer [config]]
    [ataru.config.url-helper :as url-helper]
    [ataru.email.application-email-jobs :as email]
    [ataru.forms.form-payment-info :as payment-info]
    [ataru.forms.form-store :as form-store]
    [ataru.hakija.hakija-form-service :as hakija-form-service]
    [ataru.information-request.information-request-store :as information-request-store]
    [ataru.koodisto.koodisto :as koodisto]
    [ataru.koodisto.koodisto-codes :as koodisto-codes]
    [ataru.log.audit-log :as audit-log]
    [ataru.maksut.maksut-store :as maksut-store]
    [ataru.organization-service.organization-service :as organization-service]
    [ataru.person-service.birth-date-converter :as bd-converter]
    [ataru.person-service.person-service :as person-service]
    [ataru.tarjonta-service.hakukohde :refer [populate-hakukohde-answer-options]]
    [ataru.tarjonta-service.tarjonta-parser :as tarjonta-parser]
    [ataru.tarjonta-service.tarjonta-protocol :as tarjonta-service]
    [ataru.tutkintojen-tunnustaminen.tutkintojen-tunnustaminen-store :as tutkintojen-tunnustaminen-store]
    [ataru.util :as util]
    [ataru.valinta-tulos-service.valintatulosservice-protocol :as vts]
    [ataru.applications.filtering :as application-filtering]
    [ataru.time :as time]
    [ataru.time.coerce :as time-coerce]
    [clojure.data :refer [diff]]
    [ataru.virkailija.editor.form-utils :refer [visible?]]
    [taoensso.timbre :as log]
    [ataru.schema.form-schema :as ataru-schema]
    [ataru.organization-service.session-organizations :as session-orgs]
    [schema.core :as s]
    [ataru.dob :as dob]
    [ataru.suoritus.suoritus-service :as suoritus-service]
    [ataru.applications.suoritus-filter :as suoritus-filter]
    [ataru.applications.harkinnanvaraisuus.harkinnanvaraisuus-filter :refer [filter-applications-by-harkinnanvaraisuus]]
    [ataru.application.harkinnanvaraisuus.harkinnanvaraisuus-util :refer [assoc-harkinnanvaraisuustieto]]
    [ataru.cache.cache-service :as cache]
    [ataru.applications.question-util :as question-util]
    [cheshire.core :as json]
    [clojure.set :as set]
    [clojure.string :as str]
    [ataru.person-service.person-util :as person-util]
    [ataru.kk-application-payment.kk-application-payment :as kk-application-payment]
    [ataru.kk-application-payment.kk-application-payment-permit-check :as permit-check]
    [ataru.koski.koski-service :as koski]
    [ataru.tarjonta-service.hakuaika :as hakuaika]
    [ataru.koski.koski-json-parser :refer [parse-koski-tutkinnot]]
    [ataru.tutkinto.tutkinto-util :as tutkinto-util])
  (:import
    java.io.ByteArrayInputStream
    java.security.SecureRandom
    java.util.Base64
    [javax.crypto Cipher]
    [javax.crypto.spec GCMParameterSpec SecretKeySpec]))

(defn- add-possible-corrected-code [[key value]]
  (let [code-mappings {"TT" "TE",
                       "TY" "KT",
                       "KA" "KS"}
        existing-code (second (re-matches #"arvosana-(.*)_group." key))]
    (if-let [corrected-code (get code-mappings existing-code)]
      {key value,
       (str/replace key existing-code corrected-code) (str/replace value existing-code corrected-code)}
      {key value})))

; Some current Ataru arvosana mappings do not conform to correct Opintopolku code values.
; Let's add duplicate key-value items with correct codes to the response for now.
(defn- add-correct-valintalaskenta-arvosana-codes [application]
  (update application :keyValues #(apply merge (map add-possible-corrected-code %))))

(defn coerce-request-zoned-datetime
  [value]
  (if (string? value)
    (or (time-coerce/from-string value) value)
    value))

(defn- coerce-sort-offset-time
  [sort time-key]
  (if (contains? sort :offset)
    (update-in sort [:offset time-key]
               coerce-request-zoned-datetime)
    sort))

(defn normalize-application-query
  [params]
  (update params :sort
          (fn [sort]
            (case (:order-by sort)
              "created-time" (coerce-sort-offset-time sort :created-time)
              "submitted"    (coerce-sort-offset-time sort :submitted)
              sort))))

(defn coerce-and-validate-application-query
  [params]
  (let [normalized (normalize-application-query params)]
    {:query  normalized
     :errors (s/check ataru-schema/ApplicationQuery normalized)}))

(defn coerce-and-validate-field-deadline-body
  [body]
  (let [normalized (update body :deadline coerce-request-zoned-datetime)]
    {:body   normalized
     :errors (s/check ataru-schema/FieldDeadlineBody normalized)}))

(defn- parse-application-hakukohde-reviews
  [application-key]
  (reduce
    (fn [acc {:keys [hakukohde requirement state]}]
      (update-in acc [(or hakukohde :form)] assoc (keyword requirement) state))
    {}
    (application-store/get-application-hakukohde-reviews application-key)))

(defn- parse-application-attachment-reviews
  [application-key]
  (reduce
   (fn [acc {:keys [attachment-key state hakukohde]}]
     (assoc-in acc [hakukohde attachment-key] state))
   {}
   (application-store/get-application-attachment-reviews application-key)))

(defn- populate-form-fields
  [form koodisto-cache tarjonta-info]
  (-> (koodisto/populate-form-koodisto-fields koodisto-cache form)
      (populate-hakukohde-answer-options tarjonta-info)
      (payment-info/add-payment-info-if-higher-education (:tarjonta tarjonta-info))
      (hakija-form-service/populate-can-submit-multiple-applications tarjonta-info)))

(defn fields-equal? [[new-in-left new-in-right]]
  (and (nil? new-in-left)
       (nil? new-in-right)))

(defn- remove-irrelevant-changes [field]
  (-> field
      (update :params dissoc :info-text)
      (dissoc :metadata)))

(defn forms-differ? [application tarjonta-info form-left form-right]
  (and (not= (:id form-left) (:id form-right))
       (let [answers        (group-by :key (:answers application))
             hakutoiveet    (set (:hakukohde application))
             visible-fields (fn [form]
                                (let [flat-form-fields (util/flatten-form-fields (:content form))
                                      field-by-id (util/group-by-first :id flat-form-fields)]
                                  (->> flat-form-fields
                                       (filter util/answerable?)
                                       (filter #(visible? % field-by-id answers hakutoiveet
                                                          (-> tarjonta-info :tarjonta :hakukohteet)))
                                       (map remove-irrelevant-changes))))
             fields-left    (sort-by :id (visible-fields form-left))
             fields-right   (sort-by :id (visible-fields form-right))]
         (not (fields-equal? (diff fields-left fields-right))))))

(defn- enrich-virkailija-organizations
  [organization-service m]
  (cond-> m
          (contains? m :virkailija-organizations)
          (update :virkailija-organizations
                  (partial organization-service/get-organizations-for-oids organization-service))))

(defn get-application-events
  [organization-service application-key]
  (->> (application-store/get-application-events application-key)
       (map (partial enrich-virkailija-organizations organization-service))
       (map #(dissoc % :virkailija-oid))))

(defn ->form-query
  [key]
  {:form key})

(defn ->hakukohderyhma-query
  [ryhman-hakukohteet
   authorized-organization-oids
   haku-oid
   ensisijaisesti
   rajaus-hakukohteella]
  (let [kayttajan-hakukohteet (filter #(some authorized-organization-oids (:tarjoaja-oids %))
                                      ryhman-hakukohteet)]
    (if ensisijaisesti
      (if (some? rajaus-hakukohteella)
        {:haku                         haku-oid
         :ensisijainen-hakukohde       [rajaus-hakukohteella]
         :ensisijaisesti-hakukohteissa (map :oid ryhman-hakukohteet)}
        {:haku                         haku-oid
         :ensisijainen-hakukohde       (map :oid kayttajan-hakukohteet)
         :ensisijaisesti-hakukohteissa (map :oid ryhman-hakukohteet)})
      {:haku      haku-oid
       :hakukohde (map :oid ryhman-hakukohteet)})))

(defn ->haku-query
  [haku-oid]
  {:haku haku-oid})

(defn ->ssn-query
  [ssn]
  {:ssn ssn})
(defn ->edited-hakutoiveet-query
  [edited?]
  {:edited-hakutoiveet edited?})
(defn ->dob-query
  [dob]
  {:dob dob})

(defn ->email-query
  [email]
  {:email email})

(defn ->name-query
  [name]
  {:name name})

(defn ->person-oid-query
  [person-oid]
  {:person-oid person-oid})

(defn ->person-oids-query
  [person-oids]
  {:person-oids person-oids})

(defn ->application-oid-query
  [application-oid]
  {:application-oid application-oid})

(defn ->application-oids-query
  [application-oids]
  {:application-oids application-oids})

(defn ->attachment-review-states-query
  [attachment-review-states-query]
  (when (seq attachment-review-states-query)
    {:attachment-review-states
     (into
      {}
      (map (fn [[field-id states]]
             [(name field-id)
              (keep #(when (second %) (name (first %))) states)])
           attachment-review-states-query))}))

(defn ->option-answers-query
  [option-answers]
  (when (seq option-answers)
    {:option-answers option-answers}))

(defn ->empty-query
  []
  {})

(defn ->and-query [& queries] (apply merge queries))

(defn- populate-applications-with-kk-payment-status
  [applications]
  (let [payment-states-by-application (kk-application-payment/get-kk-payment-states applications)]
    (map (fn [application]
           (if-let [kk-payment-state (get-in payment-states-by-application [(:key application) :state])]
             (assoc application :kk-payment-state kk-payment-state)
             application))
         applications)))

(defn- populate-applications-with-kk-payment-permit-checks
  [applications]
  (let [permit-checks-by-application (permit-check/get-permit-checks-for-excel (map :key applications))]
    (map (fn [application]
           (if-let [kk-payment-permit-check (get permit-checks-by-application (:key application))]
             (assoc application :kk-payment-permit-check kk-payment-permit-check)
             application))
         applications)))

(defn- populate-applications-with-permit-attachment-reviews
  [applications]
  (let [reviews-by-application (application-store/get-attachment-reviews-for-applications (map :key applications))]
    (map (fn [application]
           (let [payment-option (->> application
                                     :answers
                                     (filter #(= (:key %) kk-application-payment-choice-key))
                                     first
                                     :value)
                 attachment-key (get kk-application-payment-residence-permit-attachment-key-by-option payment-option)
                 reviews (get reviews-by-application (:key application))
                 payment-reviews (filter #(= attachment-key (:attachment_key %)) reviews)]
             (if (seq payment-reviews)
               (assoc application :residence-permit-attachments
                                  (map #(select-keys % [:state :hakukohde])
                                       payment-reviews))
               application)))
         applications)))

(defn- get-persons-for-applications
  [person-service applications]
  (person-service/get-persons
    person-service
    (distinct (keep :person-oid applications))))

(defn- populate-applications-with-person-data
  [persons applications]
  (map (fn [application]
         (let [onr-person (get persons (:person-oid application))
               person     (if (person-util/is-yksiloity? onr-person)
                            (merge {:oid            (:oidHenkilo onr-person)
                                    :preferred-name (:kutsumanimi onr-person)
                                    :last-name      (:sukunimi onr-person)
                                    :yksiloity      true
                                    :dob            (bd-converter/convert-to-finnish-format (:syntymaaika onr-person))}
                                   (when (some? (:hetu onr-person))
                                     {:ssn (:hetu onr-person)}))
                            (merge {:preferred-name (:preferred-name application)
                                    :last-name      (:last-name application)
                                    :yksiloity      false
                                    :dob            (:dob application)}
                                   (when (some? (:person-oid application))
                                     {:oid (:person-oid application)})
                                   (when (some? (:ssn application))
                                     {:ssn (:ssn application)})))]
           (-> application
               (assoc :person person)
               (dissoc :ssn :dob :person-oid :preferred-name :last-name))))
       applications))

(defn- reviews-empty-or-value-has-changed?
  [value reviews]
  (boolean (or (empty? reviews)
               (some #(not= (:state %) value) reviews))))

(defn- determine-kk-application-payment-obligation-changes
  [application-key changed-hakukohde-reviews changed-state-values changed-kk-appl-payment-obl-reviews]
  (let [new-state-value (first changed-state-values)
        existing-hakukohde-reviews (application-store/get-application-hakukohde-reviews application-key)
        hakukohde-oids-in-edit (->> (keys changed-kk-appl-payment-obl-reviews) (map name) set)
        value-changed? (->> existing-hakukohde-reviews
                            (filter
                              #(and (contains? hakukohde-oids-in-edit (:hakukohde %))
                                    (= (:requirement %) "kk-application-payment-obligation")))
                            (reviews-empty-or-value-has-changed? new-state-value))
        application (application-store/get-latest-application-by-key application-key)
        all-hakukohteet-in-application (:hakukohde application)
        other-existing-reviews-by-hakukohde (->> existing-hakukohde-reviews
                                                 (filter
                                                   #(not (contains? hakukohde-oids-in-edit (:hakukohde %))))
                                                 (group-by :hakukohde))
        ; varmistetaan, että kaikki hakukohteet ovat mukana tässä mapissa, vaikka niille ei vielä olisi yhtään reviewta
        other-reviews-by-hakukohde (merge (into {}
                                                (map
                                                  (fn [v] [v []])
                                                  all-hakukohteet-in-application))
                                          other-existing-reviews-by-hakukohde)]
    {:kk-application-payment-obligation-value-changed? value-changed?
     :application-key application-key
     :new-state-value new-state-value
     :other-reviews-by-hakukohde other-reviews-by-hakukohde
     :changed-hakukohde-reviews changed-hakukohde-reviews}))

(defn- get-kk-application-payment-obligation-related-changes
  [application-key changed-hakukohde-reviews]
  (let [changed-kk-appl-payment-obl-reviews (->> changed-hakukohde-reviews
                                                 (filter
                                                   (fn [[_ review]]
                                                     (contains? (set (keys review))
                                                                :kk-application-payment-obligation)))
                                                 (map
                                                   (fn [[hakukohde review]]
                                                     [hakukohde (select-keys review
                                                                             [:kk-application-payment-obligation])]))
                                                 (into {}))
        changed-state-values                (->> changed-kk-appl-payment-obl-reviews
                                                 (map
                                                   (fn [[_ review]]
                                                     (:kk-application-payment-obligation review)))
                                                 (remove nil?)
                                                 distinct)]
    ; sync kk-application-payment-obligation value only if it has been changed to expilicitly single new value
    (if (not= 1 (count changed-state-values))
      {:kk-application-payment-obligation-value-changed? false}
      (determine-kk-application-payment-obligation-changes
        application-key changed-hakukohde-reviews changed-state-values changed-kk-appl-payment-obl-reviews))))

(defn- sync-kk-application-payment-obligation-reviews
  ; Synchronizes kk-application-payment-obligation values to other hakukohde in the application
  [{:keys [other-reviews-by-hakukohde new-state-value changed-hakukohde-reviews application-key]}]
  (let [synced-reviews (->> other-reviews-by-hakukohde
                            (map
                              (fn [[hakukohde reviews]]
                                (let [ensured-reviews (if (contains? (set (map :requirement reviews))
                                                                     "kk-application-payment-obligation")
                                                        reviews
                                                        (conj reviews
                                                              {:requirement "kk-application-payment-obligation"}))]
                                  [hakukohde (->> ensured-reviews
                                                  (map
                                                    #(if (= (:requirement %) "kk-application-payment-obligation")
                                                      ["kk-application-payment-obligation" new-state-value]
                                                      [(:requirement %) (:state %)]))
                                                  (into {} ))])))
                            (into changed-hakukohde-reviews))]
    (log/info "Synchronizing kk-application-payment-obligation state" new-state-value
              "to hakukohde oids" (map first other-reviews-by-hakukohde)
              "in application" application-key)
    synced-reviews))

(defn- save-application-hakukohde-reviews
  [application-key hakukohde-reviews session audit-logger]
  (let [{:keys [kk-application-payment-obligation-value-changed?] :as changes}
        (get-kk-application-payment-obligation-related-changes application-key hakukohde-reviews)]
    (doseq [[hakukohde review] (if kk-application-payment-obligation-value-changed?
                                 (sync-kk-application-payment-obligation-reviews changes)
                                 hakukohde-reviews)]
      (doseq [[review-requirement review-state] review]
        (application-store/save-application-hakukohde-review
          application-key
          (name hakukohde)
          (name review-requirement)
          (name review-state)
          session
          audit-logger)))
    kk-application-payment-obligation-value-changed?))

(defn- add-selected-hakukohteet
  [states-and-filters
   haku-oid
   hakukohde-oid
   hakukohderyhma-oid
   rajaus-hakukohteella
   ryhman-hakukohteet]
  (cond (some? hakukohde-oid)
        (assoc states-and-filters :selected-hakukohteet #{hakukohde-oid})
        (some? rajaus-hakukohteella)
        (assoc states-and-filters :selected-hakukohteet #{rajaus-hakukohteella})
        (and (some? haku-oid) (some? hakukohderyhma-oid))
        (->> (map :oid ryhman-hakukohteet)
             set
             (assoc states-and-filters :selected-hakukohteet))
        :else
        states-and-filters))

(defn- add-henkilo
  [henkilot application]
  (let [person         (get henkilot (:personOid application))
        kansalaisuudet (map #(:kansalaisuusKoodi %) (:kansalaisuus person))
        aidinkieli     (when (:aidinkieli person) (select-keys (:aidinkieli person) [:kieliKoodi :kieliTyyppi]))
        asiointikieli  (or (:asiointiKieli person)
                          (get {"fi" {:kieliKoodi  "fi"
                                      :kieliTyyppi "suomi"}
                                "sv" {:kieliKoodi  "sv"
                                      :kieliTyyppi "svenska"}
                                "en" {:kieliKoodi  "en"
                                      :kieliTyyppi "English"}}
                               (or (get {"1" "fi"
                                         "2" "sv"
                                         "3" "en"}
                                        ((:keyValues application) "asiointikieli"))
                                   (:lang application))))]
    (-> application
        (assoc :person (select-keys person
                                    [:oidHenkilo
                                     :etunimet
                                     :syntymaaika
                                     :hetu
                                     :sukunimi
                                     :sukupuoli
                                     :turvakielto
                                     :kutsumanimi]))
        (assoc-in [:person :aidinkieli] aidinkieli)
        (assoc-in [:person :asiointiKieli] (select-keys asiointikieli
                                                        [:kieliKoodi
                                                         :kieliTyyppi]))
        (assoc-in  [:person :kansalaisuudet] kansalaisuudet)
        (dissoc :lang))))

(defn- add-asiointikieli [henkilot application]
  (let [asiointikieli (or (get {"1" "fi"
                                "2" "sv"
                                "3" "en"}
                            ((:keyValues application) "asiointikieli"))
                          (get-in (get henkilot (:personOid application))
                            [:asiointiKieli :kieliKoodi])
                          (:asiointikieli application))]
    (assoc application :asiointikieli asiointikieli)))

(defn- remove-irrelevant-application_hakukohde_reviews [application]
  (let [relevant-hakukohteet        (set (:hakukohde application))]
    (if (not-empty relevant-hakukohteet)
      (let [relevant-hakukohde-reviews  (->> application
                                             :application-hakukohde-reviews
                                             (filter #(contains? relevant-hakukohteet (:hakukohde %))))]
        (assoc application :application-hakukohde-reviews relevant-hakukohde-reviews))
      application)))

(defn- filter-by-attachment-review-states
  "Kenttäkohtainen liitesuodatin rajaa hakemukset kyselyssä kaikkien liitemerkintöjen perusteella. Tässä karsitaan
   hakemukset, jotka löytyivät vain suodatuksessa ohitettavien merkintöjen perusteella (ks.
   application-states/remove-attachment-reviews-ignored-in-filtering). Kysely ei ohita niitä itse, jotta
   oleskelulupatarkastuksen ehto on yhdessä paikassa (ks. payment-module/permit-check-decides-payment-obligation?)."
  [query applications]
  (if-let [[attachment-key states] (first (:attachment-review-states query))]
    (filter #(application-states/attachment-review-states-filter-matches?
               %
               attachment-key
               states
               (or (seq (:ensisijainen-hakukohde query)) (seq (:hakukohde query))))
            applications)
    applications))

(defn- filter-payment-obligated-by-nationality
  "Rajaa hakemukset niihin, joiden hakija on mahdollisesti lukuvuosimaksuvelvollinen, eli hakijalla ei ole EU- tai ETA-maan
   eikä Sveitsin kansalaisuutta. Yksilöidyn hakijan kansalaisuudet luetaan oppijanumerorekisteristä, muiden
   hakemukselta. Hakemus, jonka hakijan kansalaisuutta ei löydy kummastakaan, otetaan mukaan."
  [koodisto-cache persons applications]
  (let [exempt-country-codes         (into (kk-application-payment/eta-equivalent-country-codes koodisto-cache {})
                                           koodisto-codes/finland-equivalent-country-codes)
        nationalities-by-application (application-store/get-nationalities-for-applications (map :id applications))
        nationalities                (fn [application]
                                       (let [onr-person (get persons (:person-oid application))]
                                         (or (when (person-util/is-yksiloity? onr-person)
                                               (seq (keep :kansalaisuusKoodi (:kansalaisuus onr-person))))
                                             (get nationalities-by-application (:id application)))))]
    (filter #(application-filtering/payment-obligated-by-nationality? exempt-country-codes (nationalities %))
            applications)))

(defn- get-application-list-by-query
    [koodisto-cache
     person-service
     organization-service
     tarjonta-service
     suoritus-service
     session
     query
     sort
     states-and-filters]
    (let [applications            (->> (application-store/get-application-heading-list query sort)
                                       (map remove-irrelevant-application_hakukohde_reviews)
                                       populate-applications-with-kk-payment-status)
          ; Sivutus lasketaan kaikista haetuista hakemuksista, joten kyselyn jälkeen karsitaan vain näytettävät
          authorized-applications (->> applications
                                       (filter-by-attachment-review-states query)
                                       (aac/filter-authorized-by-session organization-service tarjonta-service suoritus-service session))
          filtered-applications   (if (application-filtering/person-info-needed-to-filter? (:filters states-and-filters))
                                    (let [persons (get-persons-for-applications person-service authorized-applications)]
                                      (application-filtering/filter-applications
                                        (populate-applications-with-person-data
                                          persons
                                          (cond->> authorized-applications
                                                   (and (seq authorized-applications)
                                                        (application-filtering/only-payment-obligated? (:filters states-and-filters)))
                                                   (filter-payment-obligated-by-nationality koodisto-cache persons)))
                                        states-and-filters))
                                    (let [applications (application-filtering/filter-applications authorized-applications states-and-filters)]
                                      (populate-applications-with-person-data
                                        (get-persons-for-applications person-service applications)
                                        applications)))]
        {:fetched-applications applications :filtered-applications filtered-applications}))

(defn- hakukohteiden-ehdolliset
  [valinta-tulos-service applications]
  (into {}
        (comp (mapcat :hakukohde)
              (distinct)
              (map #(vector % (vts/hakukohteen-ehdolliset
                               valinta-tulos-service
                               %))))
        applications))

(defn ->hakukohde-query
    [tarjonta-service hakukohde-oid ensisijaisesti]
    (let [hakukohde (tarjonta-service/get-hakukohde tarjonta-service hakukohde-oid)]
      (merge {:haku (:haku-oid hakukohde)}
             (if ensisijaisesti
               {:ensisijainen-hakukohde [hakukohde-oid]}
               {:hakukohde [hakukohde-oid]}))))

(defn- enrich-with-harkinnanvaraisuustieto
  [tarjonta-service application]
  (let [hakukohde-oids (map :hakukohdeOid (:hakutoiveet application))
        hakukohteet    (tarjonta-service/get-hakukohteet tarjonta-service hakukohde-oids)]
    (assoc-harkinnanvaraisuustieto hakukohteet application)))

(defn- enrich-with-toinen-aste-data
  [tarjonta-service form-by-haku-oid-str-cache applications]
  (let [haku-oid (first (set (map :hakuOid applications))) ;fixme, either make it work for multiple or handle it as a bad request when params result in hakemukses from different hakus
        form        (json/parse-string (cache/get-from form-by-haku-oid-str-cache haku-oid) true)
        questions (question-util/get-hakurekisteri-toinenaste-specific-questions form haku-oid)]
    (->> applications
      (map (partial enrich-with-harkinnanvaraisuustieto tarjonta-service))
      (map (partial question-util/assoc-deduced-vakio-answers-for-toinen-aste-application questions)))))

(defn- application-has-ssn [application]
  (let [answers (util/answers-by-key (:answers application))]
    (util/not-blank? (-> answers :ssn :value))))

(defn- check-review-rights [hakukohde application-keys organization-service tarjonta-service session]
  (if (not (clojure.string/blank? hakukohde))
    (aac/applications-review-authorized?
     organization-service
     tarjonta-service
     session
     [(keyword hakukohde)] ;; oikeustarkistus olettaa että hakukohde-oid on keyword
     [:edit-applications])
    (aac/applications-access-authorized?
     organization-service
     tarjonta-service
     session
     application-keys
     [:view-applications :edit-applications])))

(defn- own-review-note?
  "Muistiinpano on käyttäjän oma, kun sen tekijän oid vastaa istunnon oidia. Tuntematon tekijä
   (nil) ei ole koskaan 'oma', jottei oiditonta riviä voi poistaa pelkällä katseluoikeudella."
  [note session]
  (let [note-oid (:virkailija-oid note)]
    (and (some? note-oid)
         (= note-oid (-> session :identity :oid)))))

(defn- check-review-note-delete-rights
  "Hakukohteelliseen muistiinpanoon vaaditaan aina :edit-applications-oikeus, myös omaan:
   hakukohteelle kirjattu muistiinpano on osa hakukohteen käsittelyä.

   Hakukohteettomaan muistiinpanoon riittää oman muistiinpanon kohdalla hakemuksen
   katseluoikeus — sama oikeus jolla se on voitu lisätäkin (ks. check-review-rights).
   Toisen tekemän poistoon vaaditaan muokkausoikeus.

   Oikeustaso joustaa, organisaatiorajaus ei: molemmissa haaroissa vaaditaan yhä oikeus juuri
   tähän hakukohteeseen tai hakemukseen. Oikeuslista tarkoittaa 'jompikumpi', ks.
   session-organizations/select-organizations-for-rights."
  [note organization-service tarjonta-service session]
  (if (not (clojure.string/blank? (:hakukohde note)))
    (aac/applications-review-authorized?
     organization-service
     tarjonta-service
     session
     [(keyword (:hakukohde note))] ;; oikeustarkistus olettaa että hakukohde-oid on keyword
     [:edit-applications])
    (aac/applications-access-authorized?
     organization-service
     tarjonta-service
     session
     [(:application-key note)]
     (if (own-review-note? note session)
       [:view-applications :edit-applications]
       [:edit-applications]))))

(defn- remove-uneligibility-reasons-when-not-uneligible
  [applications]
  (map (fn [application]
         (if (and (seq (:applicationReviewNotes application))
                  (not (excel/uneligible? (:hakukohdeReviews application))))
           (update application
                   :applicationReviewNotes
                   (fn [notes]
                     (filter #(not= (:state %) "eligibility-state") notes)))
           application))
       applications))

(defn- add-payment-link [app]
  (-> app
      (assoc :paymentLink
             (when-let [payment-secret (:payment-secret app)]
               (url-helper/resolve-url
                :maksut-service.hakija-get-by-secret
                payment-secret
                (:asiointikieli app))))
      (dissoc :payment-secret)))

(defn- normalize-payment-due-date [app]
  (if (:payment-due-date app)
    (update app
            :payment-due-date
            #(time/with-time-in-zone
              %
              (time/local-time 23 59)
              (time/time-zone-for-id "Europe/Helsinki")))
    app))

(defn- to-omatsivut-application [app]
  (set/rename-keys
   app
   {:payment-state    :paymentState
    :payment-due-date :paymentDueDate
    :payment-sum      :paymentSum
    :payment-reason   :paymentReason
    :form-name        :formName}))

(defprotocol ApplicationService
  (get-person [this application])
  (get-person-for-securelink [this application])
  (get-application-with-human-readable-koodis [this application-key session with-newest-form?])
  (get-excel-report-of-applications-by-key [this application-keys selected-hakukohde selected-hakukohderyhma included-ids ids-only? sort-by-field sort-order session])
  (save-application-review [this session review])
  (mass-update-application-states [this session application-keys hakukohde-oids from-state to-state])
  ;; Ei tarkista oikeuksia: kutsujan on varmistettava :edit-applications-oikeus hakemukseen.
  (payment-triggered-processing-state-change [this session application-key state params])
  (payment-poller-processing-state-change [this application-key state])
  (send-modify-application-link-email [this attachment-deadline-service application-key payment-url session])
  (add-review-note [this session note])
  (add-review-notes [this session review-notes])
  (remove-review-note [this session note-id])
  (get-application-version-changes [this koodisto-cache session application-key])
  (omatsivut-applications [this session person-oid with-haku-aika])
  (get-applications-for-valintalaskenta [this form-by-haku-oid-str-cache session hakukohde-oid application-keys with-harkinnanvaraisuus-tieto])
  (get-application-oids-for-valintalaskenta [this session hakukohde-oids])
  (siirto-applications [this session hakukohde-oid haku-oid application-keys modified-after return-inactivated with-unapproved-payments])
  (kouta-application-count-for-hakukohde [this session hakukohde-oid])
  (suoritusrekisteri-applications [this haku-oid hakukohde-oids person-oids modified-after offset])
  (suoritusrekisteri-person-info [this haku-oid hakukohde-oids offset])
  (suoritusrekisteri-toinenaste-applications [this form-by-haku-oid-str-cache haku-oid hakukohde-oids person-oids modified-after offset])
  (get-applications-paged [this session params])
  (get-applications-persons-and-hakukohteet-by-haku [this haku])
  (get-ensisijainen-application-counts-for-haku [this haku-oid])
  (mass-delete-application-data [this session application-keys delete-ordered-by reason-of-delete])
  (mass-inactivate-applications [this session application-keys reason-of-inactivation])
  (mass-reactivate-applications [this session application-keys reason-of-reactivation])
  (valinta-tulos-service-applications [this haku-oid hakukohde-oid hakemus-oids offset include-yhteystiedot?])
  (valinta-ui-applications [this session query])
  (get-tutu-application [this application-key])
  (get-tutu-applications [this application-keys])
  (get-tutu-application-version-changes [this koodisto-cache session application-key]))


(defrecord CommonApplicationService [organization-service
                                     tarjonta-service
                                     ohjausparametrit-service
                                     audit-logger
                                     person-service
                                     valinta-tulos-service
                                     koodisto-cache
                                     job-runner
                                     liiteri-cas-client
                                     suoritus-service
                                     form-by-id-cache
                                     valintalaskentakoostepalvelu-service
                                     koski-service]
  ApplicationService
  (get-person
    [_ application]
    (let [person-from-onr (some->> (:person-oid application)
                                   (person-service/get-person person-service))]
      (person-service/parse-person application person-from-onr)))

  ;Jos hakemuksella on hetu, palautetaan hakemuksen henkilö.
  ;Jos hakemuksella ei ole hetua, palautetaan onr-henkilö PAITSI jos onr-henkilöllä on hetu.
  (get-person-for-securelink
    [_ application]
    (if (application-has-ssn application)
      (person-util/person-info-from-application application)
      (let [person-from-onr (some->> (:person-oid application)
                                     (person-service/get-person person-service))]
        (if (util/not-blank? (:hetu person-from-onr))
          (person-util/person-info-from-application application)
          (person-service/parse-person application person-from-onr)))))

  ;;  Get application that has human-readable koodisto values populated
  ;;  onto raw koodi values."
  (get-application-with-human-readable-koodis
    [this application-key session with-newest-form?]
    (when-let [application (aac/get-latest-application-by-key
                             organization-service
                             tarjonta-service
                             suoritus-service
                             audit-logger
                             session
                             application-key)]
      (let [tarjonta-info         (tarjonta-parser/parse-tarjonta-info-by-haku
                                    koodisto-cache
                                    tarjonta-service
                                    organization-service
                                    ohjausparametrit-service
                                    (:haku application)
                                    (:hakukohde application))
            form-in-application   (form-store/fetch-by-id (:form application))
            newest-form           (form-store/fetch-by-key (:key form-in-application))
            form                  (populate-form-fields (if with-newest-form?
                                                          newest-form
                                                          form-in-application)
                                                        koodisto-cache tarjonta-info)
            forms-differ?         (and (not with-newest-form?)
                                       (forms-differ? application tarjonta-info form
                                                      (populate-form-fields newest-form
                                                                            koodisto-cache tarjonta-info)))
            alternative-form      (some-> (when forms-differ?
                                            newest-form)
                                          (assoc :content [])
                                          (dissoc :organization-oid))
            requested-tutkinto-levels (tutkinto-util/koski-tutkinto-levels-in-form form)
            hakukohde-reviews     (future (parse-application-hakukohde-reviews application-key))
            attachment-reviews    (future (parse-application-attachment-reviews application-key))
            events                (future (get-application-events organization-service application-key))
            kk-payment-state      (future (kk-application-payment/get-kk-payment-state application false))
            review                (future (application-store/get-application-review application-key))
            ;; tekijän oidia ei palauteta selaimelle, vain tieto siitä onko muistiinpano oma
            ;; (oman hakukohteettoman muistiinpanon saa poistaa katseluoikeudella)
            review-notes          (future (->> (application-store/get-application-review-notes application-key)
                                               (map (partial enrich-virkailija-organizations organization-service))
                                               (map #(-> %
                                                         (assoc :own? (own-review-note? % session))
                                                         (dissoc :virkailija-oid)))))
            information-requests  (future (information-request-store/get-information-requests application-key))
            permit-checks         (future (permit-check/get-permit-checks organization-service application-key))
            master-oid            (future
                                    (some->> application
                                             :person-oid
                                             (person-service/get-person person-service)
                                             :oppijanumero))
            koski-tutkinnot       (future (when (tutkinto-util/koski-tutkinnot-in-application? application)
                                            (if (tutkinto-util/save-koski-tutkinnot? form)
                                              (application-store/koski-tutkinnot-for-application (:key application))
                                              (some->> (:person-oid application)
                                                       (koski/get-tutkinnot-for-oppija koski-service false)
                                                       :opiskeluoikeudet
                                                       (parse-koski-tutkinnot requested-tutkinto-levels)))))]
        (util/remove-nil-values {:application           (-> application
                                                            (dissoc :person-oid)
                                                            (assoc :person (get-person this application))
                                                            (merge tarjonta-info))
                                 :form                  form
                                 :latest-form           alternative-form
                                 :hakukohde-reviews     @hakukohde-reviews
                                 :attachment-reviews    @attachment-reviews
                                 :events                @events
                                 :review                @review
                                 :review-notes          @review-notes
                                 :kk-payment            @kk-payment-state
                                 :information-requests  @information-requests
                                 :kk-payment-permit-checks @permit-checks
                                 :master-oid            @master-oid
                                 :koski-tutkinnot       @koski-tutkinnot}))))

  (get-excel-report-of-applications-by-key
    [_ application-keys selected-hakukohde selected-hakukohderyhma included-ids ids-only? sort-by-field sort-order session]
    (when (aac/applications-access-authorized-including-opinto-ohjaaja? organization-service tarjonta-service suoritus-service session application-keys [:view-applications :edit-applications])
      (let [applications                     (application-store/get-applications-by-keys application-keys)
            application-reviews              (->> applications
                                                  (map :key)
                                                  application-store/get-application-reviews-by-keys
                                                  (reduce #(assoc %1 (:application-key %2) %2) {}))
            application-review-notes         (->> applications
                                                  (map :key)
                                                  application-store/get-application-review-notes-by-keys
                                                  (group-by :application-key))
            onr-persons                      (->> (map :person-oid applications)
                                                  distinct
                                                  (filter some?)
                                                  (person-service/get-persons person-service))
            applications-with-persons        (map (fn [application]
                                                      (assoc application
                                                             :person (->> (:person-oid application)
                                                                          (get onr-persons)
                                                                          (person-service/parse-person-with-master-oid application))))
                                                  applications)
            applications-with-persons-and-payment-states (-> applications-with-persons
                                                             populate-applications-with-kk-payment-status
                                                             populate-applications-with-kk-payment-permit-checks
                                                             populate-applications-with-permit-attachment-reviews)
            hakukohteiden-ehdolliset         (delay (hakukohteiden-ehdolliset valinta-tulos-service applications))
            skip-answers-to-preserve-memory? (if (not-empty included-ids)
                                               (<= 200000 (count applications))
                                               (<= 4500 (count applications)))
            lang                             (keyword (or (-> session :identity :lang) :fi))]
        (when skip-answers-to-preserve-memory? (log/warn "Answers will be skipped to preserve memory"))
        (if-let [xls (ByteArrayInputStream. (excel/export-applications liiteri-cas-client
                                                                       applications-with-persons-and-payment-states
                                                                       application-reviews
                                                                       application-review-notes
                                                                       selected-hakukohde
                                                                       selected-hakukohderyhma
                                                                       skip-answers-to-preserve-memory?
                                                                       included-ids
                                                                       ids-only?
                                                                       (keyword sort-by-field)
                                                                       (keyword sort-order)
                                                                       lang
                                                                       hakukohteiden-ehdolliset
                                                                       tarjonta-service
                                                                       koodisto-cache
                                                                       organization-service
                                                                       ohjausparametrit-service
                                                                       koski-service))]
          xls
          (throw (new RuntimeException "Excelin muodostaminen ei onnistunut"))))))

  (save-application-review
    [_ session review]
    (let [application-key (:application-key review)]
      (when (aac/applications-access-authorized?
             organization-service
             tarjonta-service
             session
             [application-key]
             [:edit-applications])
        (when-let [event-id (application-store/save-application-review review session audit-logger)]
          (tutkintojen-tunnustaminen-store/start-tutkintojen-tunnustaminen-review-state-changed-job
           job-runner
           event-id))
        (let [attachment-reviews-synced? (attachment-review-synchroniser/save-attachment-hakukohde-reviews application-key (:attachment-reviews review) session audit-logger)]
          (if (aac/applications-review-authorized?
               organization-service
               tarjonta-service
               session
               (keys (:hakukohde-reviews review))
               [:edit-applications])
            (let [needs-refresh? (save-application-hakukohde-reviews application-key (:hakukohde-reviews review) session audit-logger)]
              (tutkintojen-tunnustaminen-store/start-tutkintojen-tunnustaminen-state-change-job
               job-runner
               application-key)
              {:events (get-application-events organization-service application-key)
               :needs-refresh (or needs-refresh? attachment-reviews-synced?)})
            :forbidden)))))

  ;; Ei tarkista oikeuksia, kutsujan on tarkistettava oikeus muokata hakemusta ja sen tiloja.
  (payment-triggered-processing-state-change
    [_ session application-key state email-params]
    (let [hakukohde   "form"
          requirement "processing-state"]
      (log/info "Changing form application" application-key " processing-state to" state)
      (application-store/save-application-hakukohde-review
        application-key
        hakukohde
        requirement
        state
        session
        audit-logger)
      (let [application-id (:id (application-store/get-latest-application-by-key application-key))]
        (email/start-decision-email-job
          job-runner
          (assoc email-params :application-id application-id
                              :application-oid application-key))
        (maksut-store/add-payment-reminder
          {:application-key application-key
           :application-id application-id
           :order-id (:order-id email-params)
           :message (:message email-params)
           :lang (:lang email-params)
           :send-reminder-time
           (time/minus
             (apply time/date-time
                    (map parse-long (str/split (:due-date email-params) #"-")))
             (time/days 7))}))
      (let [hakukohde-reviews (future (parse-application-hakukohde-reviews application-key))
            events (future (get-application-events organization-service application-key))]
        (util/remove-nil-values {:events            @events
                                 :hakukohde-reviews @hakukohde-reviews}))))

  (payment-poller-processing-state-change
    [_ application-key state]
    (let [hakukohde "form"
          requirement "processing-state"]
            (log/info "Changing form application" application-key " processing-state to" state)
            (application-store/save-application-hakukohde-review
             application-key
             hakukohde
             requirement
             state
             nil
             audit-logger)))

  (mass-update-application-states
    [_ session application-keys hakukohde-oids from-state to-state]
    (when (aac/applications-access-authorized?
           organization-service
           tarjonta-service
           session
           application-keys
           [:edit-applications])
      (application-store/mass-update-application-states
       session
       application-keys
       hakukohde-oids
       from-state
       to-state
       audit-logger)))

  (send-modify-application-link-email
    [_ attachment-deadline-service application-key payment-url session]
    (when-let [application-id (:id (aac/get-latest-application-by-key
                                    organization-service
                                    tarjonta-service
                                    suoritus-service
                                    audit-logger
                                    session
                                    application-key))]
      (application-store/add-new-secret-to-application application-key)
      (email/start-email-submit-confirmation-job attachment-deadline-service koodisto-cache tarjonta-service organization-service ohjausparametrit-service job-runner application-id payment-url)
      (enrich-virkailija-organizations
       organization-service
       (application-store/add-application-event {:application-key application-key
                                                 :event-type      "modification-link-sent"}
                                                session))))

  (add-review-note [_ session note]
    (let [hakukohde (:hakukohde note)
          review-note-rights (check-review-rights hakukohde [(:application-key note)] organization-service tarjonta-service session)]
      (when review-note-rights
        (enrich-virkailija-organizations
         organization-service
         (application-store/add-review-note note session audit-logger)))))

  (add-review-notes [_ session review-notes]
    (let [hakukohde (:hakukohde review-notes) ;; jos on hakukohderajaus, on vaan yksi valittu hakukohde
          review-note-rights (check-review-rights hakukohde (:application-keys review-notes) organization-service tarjonta-service session)]
      (when review-note-rights
        (let [notes (map
                      #(assoc {} :application-key %
                        :notes                    (:notes review-notes)
                        :hakukohde                (:hakukohde review-notes)
                        :state-name               (:state-name review-notes))
                      (:application-keys review-notes))]
          ;; mapv, jotta tallennus ja auditlokitus tapahtuvat pyynnön käsittelyn aikana
          ;; eivätkä vasta vastausta serialisoitaessa
          (mapv
           #(enrich-virkailija-organizations organization-service (application-store/add-review-note % session audit-logger))
           notes)))))

  (remove-review-note [_ session note-id]
    (if-let [note (application-store/get-review-note-by-id note-id)]
      (if (check-review-note-delete-rights note
                                           organization-service
                                           tarjonta-service
                                           session)
        (application-store/remove-review-note note session audit-logger)
        (do
          (audit-log/log audit-logger
                         ;; own-note erottaa "toisen muistiinpano" -epäonnistumisen siitä, ettei
                         ;; käyttäjällä ole lainkaan oikeutta hakemukseen tai hakukohteeseen
                         {:new       {:attempted "remove-review-note"
                                      :own-note  (own-review-note? note session)}
                          :id        {:applicationOid (:application-key note)
                                      :noteId         (str note-id)}
                          :session   session
                          :operation audit-log/operation-failed})
          :unauthorized))
      :not-found))

  (get-application-version-changes
    [_ koodisto-cache session application-key]
    (when (aac/application-view-authorized?
            organization-service
            tarjonta-service
            suoritus-service
            session
            application-key)
      (application-store/get-application-version-changes koodisto-cache
                                                         application-key)))

  (omatsivut-applications
    [_ session person-oid with-haku-aika]
    (let [get-hakuaika-for-opiskelijavalinta        (fn[app]
                                                      (let [haku (tarjonta-service/get-haku tarjonta-service (:haku app))
                                                            haun-hakuaika (hakuaika/haun-hakuaika-end-and-on haku)]
                                                        (when haun-hakuaika
                                                          {:hakuaikaEnds (:end haun-hakuaika) :hakuaikaIsOn (:on haun-hakuaika)})))
          mark-whether-application-is-in-processing (fn[app]
                                                      (-> app
                                                          (assoc :processing (util/application-in-processing? (:application-hakukohde-reviews app)))
                                                          (dissoc :application-hakukohde-reviews)))
          apply-hakuaika-if-necessary               (fn[app]
                                                      (cond
                                                        (and with-haku-aika (some? (:haku app)))
                                                        (merge app (get-hakuaika-for-opiskelijavalinta app))
                                                        :else
                                                        app))]
      (->> (get (person-service/linked-oids person-service [person-oid]) person-oid)
           :linked-oids
           (mapcat #(aac/omatsivut-applications organization-service session %))
           (map mark-whether-application-is-in-processing)
           (map apply-hakuaika-if-necessary)
           (map normalize-payment-due-date)
           (map add-payment-link)
           (map to-omatsivut-application))))

  (get-applications-for-valintalaskenta
    [_ form-by-haku-oid-str-cache session hakukohde-oid application-keys with-harkinnanvaraisuus-tieto]
    (if-let [applications (kk-application-payment/remove-kk-applications-with-unapproved-payments
                            (aac/get-applications-for-valintalaskenta
                              organization-service
                              session
                              hakukohde-oid
                              application-keys)
                            :hakemusOid)]
      (let [henkilot        (->> applications
                                 (map :personOid)
                                 distinct
                                 (person-service/get-persons person-service))
            yksiloimattomat (->> henkilot
                                 vals
                                 (remove #(person-util/is-yksiloity? %))
                                 (map :oidHenkilo)
                                 distinct
                                 seq)
            enriched-applications (as-> applications as
                                    (map (partial add-asiointikieli henkilot) as)
                                    (map add-correct-valintalaskenta-arvosana-codes as)
                                    (if (and with-harkinnanvaraisuus-tieto (not-empty as))
                                      (enrich-with-toinen-aste-data tarjonta-service form-by-haku-oid-str-cache as)
                                      as))]
        {:yksiloimattomat yksiloimattomat
         :applications    enriched-applications})
      {:unauthorized nil}))

  (get-application-oids-for-valintalaskenta
    [_ session hakukohde-oids]
    (if-let [application-oids (aac/get-application-oids-for-valintalaskenta
                                organization-service
                                session
                                hakukohde-oids)]
      {:application-oids application-oids}
      {:unauthorized nil}))

  (siirto-applications
    [_ session hakukohde-oid haku-oid application-keys modified-after return-inactivated with-unapproved-payments]
    (if-let [applications (-> (aac/siirto-applications
                                tarjonta-service
                                organization-service
                                session
                                hakukohde-oid
                                haku-oid
                                application-keys
                                modified-after
                                return-inactivated)
                              (remove-uneligibility-reasons-when-not-uneligible))]
      (let [filtered-applications (if with-unapproved-payments
                                    applications
                                    (kk-application-payment/remove-kk-applications-with-unapproved-payments
                                      applications
                                      :hakemusOid))
            henkilot        (->> filtered-applications
                                 (map :personOid)
                                 distinct
                                 (person-service/get-persons person-service))
            yksiloimattomat (->> henkilot
                                 (keep (fn [[oid h]]
                                         (when-not (person-util/is-yksiloity? h)
                                           oid)))
                                 distinct
                                 seq)]
        {:yksiloimattomat yksiloimattomat
         :applications    (map (partial add-henkilo henkilot) filtered-applications)})
      {:unauthorized nil}))

  (kouta-application-count-for-hakukohde
    [_ session hakukohde-oid]
    (if-let [application-count (aac/kouta-application-count-for-hakukohde
                                organization-service
                                tarjonta-service
                                session
                                hakukohde-oid)]
      {:applicationCount application-count}
      {:unauthorized nil}))

  (suoritusrekisteri-applications
    [_ haku-oid hakukohde-oids person-oids modified-after offset]
    (let [person-oids (when (seq person-oids)
                        (mapcat #(:linked-oids (second %)) (person-service/linked-oids person-service person-oids)))
          applications (application-store/suoritusrekisteri-applications haku-oid hakukohde-oids person-oids modified-after offset)
          update-fn kk-application-payment/remove-kk-applications-with-unapproved-payments]
      (update applications :applications update-fn :oid)))

  (suoritusrekisteri-person-info
    [_ haku-oid hakukohde-oids offset]
    (application-store/suoritusrekisteri-person-info haku-oid hakukohde-oids offset))

  (suoritusrekisteri-toinenaste-applications
    [_ form-by-haku-oid-str-cache haku-oid hakukohde-oids person-oids modified-after offset]
    (let [form        (json/parse-string (cache/get-from form-by-haku-oid-str-cache haku-oid) true)
          person-oids (when (seq person-oids)
                        (mapcat #(:linked-oids (second %)) (person-service/linked-oids person-service person-oids)))
          questions (question-util/get-hakurekisteri-toinenaste-specific-questions form haku-oid)
          haun-hakukohteet (tarjonta-service/hakukohde-search tarjonta-service haku-oid nil)
          urheilija-amm-hakukohdes (->> haun-hakukohteet
                                        (filter (fn [hakukohde] (seq (set/intersection
                                                                  (:urheilijan-amm-groups questions)
                                                                  (set (:ryhmaliitokset hakukohde))))))
                                        (map :oid)
                                        distinct)]
      (application-store/suoritusrekisteri-applications-toinenaste
        haku-oid hakukohde-oids
        person-oids
        modified-after
        offset
        questions
        urheilija-amm-hakukohdes
        haun-hakukohteet)))

  (valinta-tulos-service-applications
    [_ haku-oid hakukohde-oid hakemus-oids offset include-yhteystiedot?]
    (let [applications (application-store/valinta-tulos-service-applications
                         haku-oid
                         hakukohde-oid
                         hakemus-oids
                         offset
                         include-yhteystiedot?)
          update-fn kk-application-payment/remove-kk-applications-with-unapproved-payments]
      (update applications :applications update-fn :oid)))

  (valinta-ui-applications
    [_ session query]
      (let [applications (kk-application-payment/remove-kk-applications-with-unapproved-payments
                           (aac/valinta-ui-applications
                             organization-service
                             tarjonta-service
                             person-service
                             session
                             query)
                           :oid)]
        (->> applications
             (map #(dissoc % :hakukohde))
             (map #(clojure.set/rename-keys % {:haku-oid      :hakuOid
                                               :person-oid    :personOid
                                               :asiointikieli :asiointiKieli})))))

  (get-applications-paged
    [_ session params]
    (let [{:keys [form-key
                  hakukohde-oid
                  hakukohderyhma-oid
                  haku-oid
                  ensisijaisesti
                  rajaus-hakukohteella
                  ssn
                  dob
                  email
                  name
                  person-oid
                  application-oid
                  attachment-review-states
                  option-answers
                  sort
                  states-and-filters]} params
          ensisijaisesti               (boolean ensisijaisesti)
          organization-oid-authorized? (session-orgs/run-org-authorized
                                         session
                                         organization-service
                                         [:view-applications :edit-applications]
                                         (fn [] (constantly false))
                                         (fn [oids] #(contains? oids %))
                                         (fn [] (constantly true)))
          ryhman-hakukohteet           (when (and (some? haku-oid) (some? hakukohderyhma-oid))
                                         (filter (fn [hakukohde]
                                                   (some #(= hakukohderyhma-oid %) (:ryhmaliitokset hakukohde)))
                                                 (tarjonta-service/hakukohde-search tarjonta-service haku-oid nil)))
          edited-hakutoiveet?          (-> states-and-filters :filters :only-edited-hakutoiveet :edited)
          unedited-hakutoiveet?        (-> states-and-filters :filters :only-edited-hakutoiveet :unedited)
          person-oids                  (when-let [oppilaitos-oid (:school-filter states-and-filters)]
                                         (let [hakuajat (if (some? haku-oid)
                                                          (:hakuajat (tarjonta-service/get-haku tarjonta-service haku-oid))
                                                          (->> (tarjonta-service/get-hakukohde tarjonta-service hakukohde-oid)
                                                               :haku-oid
                                                               (tarjonta-service/get-haku tarjonta-service)
                                                               :hakuajat))
                                               hakuvuodet (->> hakuajat
                                                               (map #(suoritus-filter/year-for-suoritus-filter (:end %)))
                                                               distinct)
                                               valitut-luokat (set (:classes-of-school states-and-filters))
                                               oppilaitoksen-opiskelijat-ja-luokat (suoritus-service/oppilaitoksen-opiskelijat-useammalle-vuodelle suoritus-service
                                                                                                                                                   oppilaitos-oid
                                                                                                                                                   hakuvuodet)]
                                           (->> oppilaitoksen-opiskelijat-ja-luokat
                                                (filter #(or
                                                           (empty? valitut-luokat)
                                                           (contains? valitut-luokat (:luokka %))))
                                                (map :person-oid)
                                                (aac/linked-oids-for-person-oids person-service)
                                                distinct)))]
        (when-let [query (->and-query
                           (cond (some? form-key)
                                 (->form-query form-key)
                                 (and (some? haku-oid) (some? hakukohderyhma-oid))
                                 (->hakukohderyhma-query
                                   ryhman-hakukohteet
                                   organization-oid-authorized?
                                   haku-oid
                                   ensisijaisesti
                                   rajaus-hakukohteella)
                                 (some? hakukohde-oid)
                                 (->hakukohde-query tarjonta-service hakukohde-oid ensisijaisesti)
                                 (some? haku-oid)
                                 (->haku-query haku-oid)
                                 :else
                                 (->empty-query))
                           (cond (not= edited-hakutoiveet? unedited-hakutoiveet?)
                                 (->edited-hakutoiveet-query edited-hakutoiveet?)
                                 :else
                                 (->empty-query))
                           (cond (some? ssn)
                                 (->ssn-query ssn)
                                 (and (some? dob) (dob/dob? dob))
                                 (->dob-query dob)
                                 (some? email)
                                 (->email-query email)
                                 (some? name)
                                 (->name-query name)
                                 (some? person-oid)
                                 (->person-oid-query person-oid)
                                 (boolean (seq person-oids))
                                 (->person-oids-query person-oids)
                                 (some? application-oid)
                                 (->application-oid-query application-oid))
                           (->attachment-review-states-query attachment-review-states)
                           (->option-answers-query option-answers))]
          (let [fetch-applications?                         (or (not (:school-filter states-and-filters)) (boolean (seq person-oids)))
                filters-with-hakukohteet                    (add-selected-hakukohteet states-and-filters
                                                              haku-oid
                                                              hakukohde-oid
                                                              hakukohderyhma-oid
                                                              rajaus-hakukohteella
                                                              ryhman-hakukohteet)
                fetched-and-filtered-applications           (if fetch-applications?
                                                              (get-application-list-by-query
                                                                koodisto-cache
                                                                person-service
                                                                organization-service
                                                                tarjonta-service
                                                                suoritus-service
                                                                session
                                                                query
                                                                sort
                                                                filters-with-hakukohteet)
                                                              {:fetched-applications [] :filtered-applications []})
                filtered-applications-by-harkinnanvaraisuus (filter-applications-by-harkinnanvaraisuus
                                                              (partial suoritus-service/hakemusten-harkinnanvaraisuus-suorituspalvelusta suoritus-service)
                                                              (:filtered-applications fetched-and-filtered-applications)
                                                              filters-with-hakukohteet)]
            {:applications filtered-applications-by-harkinnanvaraisuus
             :sort         (merge {:order-by (:order-by sort)
                                   :order    (:order sort)}
                                  (when-let [a (first (drop 999 (:fetched-applications fetched-and-filtered-applications)))]
                                    {:offset (case (:order-by sort)
                                               "applicant-name" {:key            (:key a)
                                                                 :last-name      (:last-name a)
                                                                 :preferred-name (:preferred-name a)}
                                               "submitted"      {:key       (:key a)
                                                                 :submitted (:submitted a)}
                                               "created-time"   {:key          (:key a)
                                                                 :created-time (:created-time a)})}))}))))

  (get-applications-persons-and-hakukohteet-by-haku
    [_ haku]
    (application-store/get-applications-persons-and-hakukohteet haku))

  (get-ensisijainen-application-counts-for-haku
    [_ haku-oid]
    (into {} (map (fn [item] [(:hakukohde_oid item) (:count item)]) (application-store/get-ensisijainen-applications-counts-for-haku haku-oid))))

  (mass-delete-application-data
    [_ session application-keys delete-ordered-by reason-of-delete]
    (when (aac/applications-access-authorized?
            organization-service
            tarjonta-service
            session
            application-keys
            [:edit-applications])
      (application-store/mass-delete-application-data
        session
        application-keys
        delete-ordered-by
        reason-of-delete
        audit-logger)))

  (mass-inactivate-applications
    [_ session application-keys reason-of-inactivation]
    (when (aac/applications-access-authorized?
            organization-service
            tarjonta-service
            session
            application-keys
            [:edit-applications])
      (application-store/mass-inactivate-applications
        session
        application-keys
        reason-of-inactivation
        audit-logger)))

  (mass-reactivate-applications
    [_ session application-keys reason-of-reactivation]
    (when (aac/applications-access-authorized?
            organization-service
            tarjonta-service
            session
            application-keys
            [:edit-applications])
      (application-store/mass-reactivate-applications
        session
        application-keys
        reason-of-reactivation
        audit-logger)))

  (get-tutu-application
    [_ application-key]
    (let
      [application (application-store/get-tutu-application application-key)]
      (when (not-empty application)
        (first (application-util/enrich-persons-from-onr person-service [application])))))

  (get-tutu-applications
    [_ application-keys]
    (let
      [applications (application-store/get-tutu-applications application-keys)]
      (application-util/enrich-persons-from-onr person-service applications)))

  (get-tutu-application-version-changes
    [_ koodisto-cache session application-key]
    (when (aac/application-view-authorized?
            organization-service
            tarjonta-service
            suoritus-service
            session
            application-key)
      (application-store/get-tutu-application-version-changes koodisto-cache
                                                         application-key))))

(s/defn ^:always-validate query-applications-paged
  [application-service
   session
   params :- ataru-schema/ApplicationQuery] :- ataru-schema/ApplicationQueryResponse
  (get-applications-paged application-service session params))

(defn- init-cipher
  [nonce mode]
  (let [cipher   (Cipher/getInstance "AES/GCM/NoPadding")
        key      (-> (:secret-key (:application-key-masking config))
                     (.getBytes "UTF-8")
                     ((fn [bs] (.decode (Base64/getDecoder) bs)))
                     (SecretKeySpec. "AES"))
        gcm-spec (new GCMParameterSpec 128 nonce 0 12)]
    (.init cipher mode key gcm-spec)
    cipher))

(defn mask-application-key
  [application-key]
  (let [nonce (let [ba (byte-array 12)]
                (.nextBytes (new SecureRandom) ba)
                ba)]
    (new String
         (->> (.doFinal (init-cipher nonce Cipher/ENCRYPT_MODE) (.getBytes application-key "UTF-8"))
              (concat nonce)
              byte-array
              (.encode (Base64/getUrlEncoder)))
         "UTF-8")))

(defn unmask-application-key
  [string]
  (try
    (let [input (.decode (Base64/getUrlDecoder) (.getBytes string "UTF-8"))]
      (new String
           (.doFinal (init-cipher input Cipher/DECRYPT_MODE) input 12 (- (alength input) 12))
           "UTF-8"))
    (catch Exception e
      (log/error e "Failed to unmask" string)
      nil)))

(defn start-automatic-eligibility-if-ylioppilas-job-for-haku
  [job-runner haku-oid]
  (log/info (str "Running automatic eligibility job for haku " haku-oid))
  (let [ids (application-store/get-application-ids-for-haku haku-oid)]
    (log/info (str "Found " (count ids) " active applications for haku " haku-oid))
    (doall
      (for [id ids]
        (automatic-eligibility/start-automatic-eligibility-if-ylioppilas-job
          job-runner
          id)))))

(defn new-application-service [] (->CommonApplicationService nil nil nil nil nil nil nil nil nil nil nil nil nil))
