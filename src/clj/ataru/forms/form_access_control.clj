(ns ataru.forms.form-access-control
  (:require
    [ataru.forms.form-store :as form-store]
    [ataru.schema.form-schema :as form-schema]
    [clojure.walk :refer [prewalk]]
    [ataru.util :as util]
    [ataru.virkailija.editor.form-diff :as form-diff]
    [ataru.tarjonta-service.tarjonta-protocol :as tarjonta-protocol]
    [ataru.organization-service.session-organizations :as session-orgs]
    [ataru.middleware.user-feedback :refer [user-feedback-exception]]
    [ataru.tarjonta.haku :as haku]
    [ataru.forms.form-payment-info :as payment-info]
    [ataru.kk-application-payment.utils :as payment-utils]
    [ataru.time :as time]
    [ataru.component-data.person-info-module :as person-info-module]
    [taoensso.timbre :as log]))

(def synthetic-application-permalock-user "synteettinen_hakemus")

(defn- form-allowed-by-id?
  [authorized-organization-oids form-id]
  (contains? authorized-organization-oids
             (form-store/get-organization-oid-by-id form-id)))

(defn- authorized-by-tarjoaja?
  [authorized-organization-oids hakukohde]
  (let [tarjoajat       (set (:tarjoaja-oids hakukohde))
        hakukohderyhmat (set (:ryhmaliitokset hakukohde))]
    (boolean (some authorized-organization-oids
                   (concat tarjoajat hakukohderyhmat)))))

(defn- form-allowed-by-haku?
  [tarjonta-service authorized-organization-oids form-key]
  (let [hakus (tarjonta-protocol/hakus-by-form-key tarjonta-service form-key)]
    (and
      (not-any? haku/toisen-asteen-yhteishaku? hakus)
      (->> hakus
        (mapcat :hakukohteet)
        (tarjonta-protocol/get-hakukohteet tarjonta-service)
        (some #(authorized-by-tarjoaja? authorized-organization-oids %))
        boolean))))

(defn- form-editable-by-organizations?
  "Editorin näkyvyyssääntö: lomake kuuluu jollekin annetuista organisaatioista
   tai jokin niistä on lomaketta käyttävän haun hakukohteen tarjoaja."
  [tarjonta-service authorized-organization-oids form]
  (or (contains? authorized-organization-oids (:organization-oid form))
      (form-allowed-by-haku? tarjonta-service authorized-organization-oids (:key form))))

(defn form-visible-to-user?
  "Lomake näkyy käyttäjälle editorissa, kun käyttäjällä on lomakkeen
   muokkausoikeus joko lomakkeen omistavaan organisaatioon tai lomaketta
   käyttävän haun hakukohteen tarjoajaan. Rekisterinpitäjä näkee kaikki lomakkeet."
  [form session tarjonta-service organization-service]
  (session-orgs/run-org-authorized
    session
    organization-service
    [:form-edit]
    (constantly false)
    (fn [org-oids]
      (form-editable-by-organizations? tarjonta-service org-oids form))
    (constantly true)))

(defn get-organizations-with-edit-rights
  [session]
  (if (:selected-organization session)
    (if (or (-> session :identity :superuser)
            (contains? (set (-> session :selected-organization :rights)) "form-edit"))
      [(:selected-organization session)]
      [])
    (-> session
        :identity
        :user-right-organizations
        :form-edit)))

(defn- check-lock-authorization [{:keys [key]} session tarjonta-service form]
  (when (= (:locked-by-oid form) synthetic-application-permalock-user)
    (throw (user-feedback-exception
            (format "Synteettistä hakemuslomaketta ei voi avata muokattavaksi"))))
  (when-not (-> session :identity :superuser)
    (let [haut (tarjonta-protocol/hakus-by-form-key tarjonta-service key)]
      (when (some :yhteishaku haut)
        (throw (user-feedback-exception
                (format "Lukitseminen ja avaaminen yhteishaussa vain rekisterinpitäjän oikeuksilla")))))))

(defn- check-edit-authorization [form session tarjonta-service organization-service do-fn]
  (when (not (:organization-oid form))
    (throw
     (user-feedback-exception "Lomaketta ei ole kytketty organisaatioon")))
  (session-orgs/run-org-authorized
   session
   organization-service
   [:form-edit]
   (fn []
     (throw
      (user-feedback-exception "Käyttäjällä ei lomakkeen muokkausoikeutta")))
   (fn [org-oids]
     (if-let [form-id (:id form)]
       (when (not (or (form-allowed-by-id? org-oids form-id)
                      (form-allowed-by-haku? tarjonta-service org-oids (:key form))))
         (throw
          (user-feedback-exception
           (str "Käyttäjällä ei oikeutta muokata lomaketta "
                (:key form)))))
       (when (not (contains? org-oids (:organization-oid form)))
         (throw
          (user-feedback-exception
           (str "Käyttäjällä ei oikeutta luoda lomaketta organisaatiolle "
                (:organization-oid form))))))
     (do-fn))
   (fn []
     (do-fn))))

(defn check-form-edit-authorized-by-key
  "check-edit-authorization lomakkeen avaimella. Käytetään reiteillä joilla on avain muttei
   lomaketta — esim. sähköpostipohjat, jotka ovat lomakkeen konfiguraatiota ja vaativat siksi
   saman :form-edit-oikeuden kuin lomakkeen muokkaus."
  [form-key session tarjonta-service organization-service do-fn]
  (if-let [form (form-store/fetch-by-key form-key)]
    (check-edit-authorization form session tarjonta-service organization-service do-fn)
    (throw (user-feedback-exception (str "Lomaketta avaimella " form-key " ei löytynyt")))))

(defn- check-form-field-id-duplicates
  [form]
  (let [form-element-ids (atom [])]
    (prewalk
      (fn [x]
        (when (and (map-entry? x)
                   (= :id (key x)))
          (swap! form-element-ids conj (val x)))
        x)
      (:content form))
    (when (and
            (not-empty @form-element-ids)
            (not (apply distinct? @form-element-ids)))
      (throw (Exception. (str "Duplicate element id in form (" (:key form) "): " (pr-str (keep #(when (< 1 (second %)) (first %))
                                                                             (frequencies @form-element-ids)))))))))

(defn- hakuaika-alkanut-hakuajoissa?
  [now hakuajat]
  (boolean (some #(not (time/after? (:start %) now)) hakuajat)))

(defn hakuaika-alkanut?
  "Palauttaa true, jos jonkin lomaketta käyttävän haun tai sen hakukohteen hakuaika on
  alkanut. Hakuaika katsotaan alkaneeksi myös sen päätyttyä. Jatkuvan haun alkaminen
  sisältyy haun hakuaikoihin. Hakukohteet haetaan vain, jos minkään haun hakuaika ei
  ole alkanut."
  [tarjonta-service form-key]
  (let [now  (time/now)
        haut (tarjonta-protocol/hakus-by-form-key tarjonta-service form-key)]
    (boolean
      (or (some #(hakuaika-alkanut-hakuajoissa? now (:hakuajat %)) haut)
          (when-let [hakukohde-oids (seq (mapcat :hakukohteet haut))]
            (some #(hakuaika-alkanut-hakuajoissa? now (:hakuajat %))
                  (tarjonta-protocol/get-hakukohteet tarjonta-service hakukohde-oids)))))))

(defn- allow-hakeminen-tunnistautuneena?
  [form]
  (boolean (get-in form [:properties :allow-hakeminen-tunnistautuneena])))

(defn- check-allow-hakeminen-tunnistautuneena-change
  "Estää tunnistautuneena hakeutumisen asetuksen muuttamisen, kun lomaketta käyttävän
  haun hakuaika on alkanut. Rekisterinpitäjä voi muuttaa asetusta aina. Uudelle lomakkeelle
  ja lomakkeelle ilman hakuja asetusta voi aina muuttaa."
  [previous-version form session tarjonta-service]
  (when (and (some? previous-version)
             (not (-> session :identity :superuser))
             (not= (allow-hakeminen-tunnistautuneena? previous-version)
                   (allow-hakeminen-tunnistautuneena? form))
             (hakuaika-alkanut? tarjonta-service (:key previous-version)))
    (throw (user-feedback-exception
            "Tunnistautuneena hakeutumisen asetusta ei voi muuttaa hakuajan alettua."))))

(defn- form-to-be-saved
  "Lomakkeen viimeisin versio, johon tallennus kohdistuu, tai nil uudelle lomakkeelle.
  Tallennus kohdistuu :id:n lomakkeeseen, joten olematon :id hylätään. Ilman :id:tä
  tallennetaan vain uusi lomake, joten olemassa olevaa avainta ei hyväksytä."
  [form]
  (cond
    (some? (:id form))
    (or (form-store/fetch-latest-version (:id form))
        (throw (user-feedback-exception (str "Lomaketta " (:id form) " ei löytynyt"))))

    (and (some? (:key form))
         (some? (form-store/latest-id-by-key (:key form))))
    (throw (user-feedback-exception (str "Lomake " (:key form) " on jo olemassa")))

    :else
    nil))

(defn post-form [form session tarjonta-service organization-service audit-logger]
  (let [organization-oids (map :oid (get-organizations-with-edit-rights session))
        first-org-oid     (first organization-oids)
        form-with-org     (-> form
                              (assoc :organization-oid (or (:organization-oid form) first-org-oid))
                              (person-info-module/ensure-payment-module-person-info))
        previous-version  (form-to-be-saved form)]
    (check-form-field-id-duplicates form)
    (check-edit-authorization
     ;; Oikeus tarkistetaan lomakkeelle, johon tallennus kohdistuu, eikä pyynnön :key-arvolle.
     (cond-> form-with-org
       (some? previous-version) (assoc :key (:key previous-version)))
     session
     tarjonta-service
     organization-service
     (fn []
       (check-allow-hakeminen-tunnistautuneena-change previous-version form session tarjonta-service)
       (form-store/create-form-or-increment-version!
        (assoc
         form-with-org
         :created-by (-> session :identity :username))
        session
        audit-logger)))))

(defn update-form-payment-info
  [form-key payment-type processing-fee decision-fee session tarjonta-service organization-service audit-logger]
  (log/info (str "New payment info for form " form-key ": " [payment-type processing-fee decision-fee]))
  (let [form (form-store/fetch-by-key form-key)
        superuser? (-> session :identity :superuser)
        has-applications? (form-store/form-has-applications form-key)]
    (when (not superuser?) (throw (user-feedback-exception "Vain rekisterinpitäjä voi muokata lomakkeen maksutietoja.")))
    (when (nil? form) (throw (user-feedback-exception (str "Lomaketta avaimella " form-key " ei löytynyt"))))
    (when has-applications? (throw (user-feedback-exception (str "Lomakkeella " form-key " on hakemuksia."))))
    (let [updated-form (payment-info/set-payment-info form {:type payment-type
                                                            :processing-fee processing-fee
                                                            :decision-fee decision-fee})]
      (log/info (str "Saving new payment info for " form-key))
      (post-form updated-form session tarjonta-service organization-service audit-logger))))

(defn- validate-form-field-id-change [form old-field-id new-field-id superuser? has-applications?]
  (when (not superuser?) (throw (user-feedback-exception "Ei oikeuksia muokata lomakkeen kentän id:tä.")))
  (when has-applications? (throw (user-feedback-exception (str "Lomakkeella " (:key form) " on hakemuksia."))))
  (let [content (-> form :content util/flatten-form-fields)
        contains-old-id? (some? (first (filter #(= (:id %) old-field-id) content)))
        contains-new-id? (some? (first (filter #(= (:id %) new-field-id) content)))]
    (when (not contains-old-id?) (throw (user-feedback-exception (str "Lomakkeelta ei löytynyt kenttää vanhalla id:llä " old-field-id))))
    (when contains-new-id? (throw (user-feedback-exception (str "Lomakkeelta löytyi jo kenttä uudella id:llä " new-field-id))))))

(defn update-field-id-in-form
  [form-key old-field-id new-field-id session tarjonta-service organization-service audit-logger]
  (log/info (str "Updating field in form " form-key "from " old-field-id " to " new-field-id))
  (let [superuser? (-> session :identity :superuser)
        form (form-store/fetch-by-key form-key)
        has-applications? (form-store/form-has-applications form-key)]
    (when (nil? form) (throw (user-feedback-exception (str "Lomaketta avaimella " form-key " ei löytynyt"))))
    (validate-form-field-id-change form old-field-id new-field-id superuser? has-applications?)
    (let [update-form-content-fn (fn [content] (clojure.walk/postwalk (fn [x]
                                                                        (if (and (map-entry? x)
                                                                                 (= (key x) :id)
                                                                                 (= (val x) old-field-id))
                                                                          [:id new-field-id] x)) content))
          updated-form (update form :content update-form-content-fn)]
      (log/info (str "Saving updated form " form-key ", changed field id " old-field-id " to " new-field-id))
      (post-form updated-form session tarjonta-service organization-service audit-logger))))

(defn- update-payment-module-to-form
  [form session audit-logger]
  (let [updated-form (payment-utils/update-payment-module-in-form form)]
    (log/info "updating kk-application-payment-module to form " (:key form) " with id " (:id form))
    (form-store/create-form-or-increment-version! updated-form session audit-logger)
    "Lomakkeen maksumoduuli päivitetty"))

(defn- add-payment-module-to-form
  [form session audit-logger]
  (let [updated-form (payment-utils/inject-payment-module-to-form form)]
    (log/info "adding kk-application-payment-module to form " (:key form) " with id " (:id form))
    (form-store/create-form-or-increment-version! updated-form session audit-logger)
    "Lisätty maksumoduuli lomakkeelle"))

(defn upsert-kk-application-payment-module [form-key session audit-logger]
  (log/info (str "Upserting kk-application-payment-module to form " form-key))
  (when (not (-> session :identity :superuser)) (throw (user-feedback-exception "Ei oikeuksia muokata lomaketta")))
  (let [form (form-store/fetch-by-key-for-kk-payment-module-job form-key)]
    (when (nil? form) (throw (user-feedback-exception (str "Lomaketta avaimella " form-key " ei löytynyt"))))
    (if (payment-utils/has-payment-module? form)
      (update-payment-module-to-form form session audit-logger)
      (add-payment-module-to-form form session audit-logger))))

(defn hakuaika-alkanut-for-editor?
  "Lomakkeen muokkaajalle: onko lomaketta käyttävän haun hakuaika alkanut."
  [form-key session tarjonta-service organization-service]
  (let [form (or (form-store/fetch-by-key form-key)
                 (throw (user-feedback-exception (str "Lomaketta " form-key " ei löytynyt"))))]
    (check-edit-authorization
      form
      session
      tarjonta-service
      organization-service
      (fn [] (hakuaika-alkanut? tarjonta-service form-key)))))

(defn edit-form-with-operations
  [id operations session tarjonta-service organization-service audit-logger]
  (let [latest-version (form-store/fetch-form id)]
    (if (:locked latest-version)
      (throw (user-feedback-exception "Lomakkeen muokkaus on estetty."))
      (let [coerced-form (form-schema/form-coercer latest-version)
            updated-form (form-diff/apply-operations coerced-form operations)]
        (post-form updated-form session tarjonta-service organization-service audit-logger)))))

(defn delete-form [form-id session tarjonta-service organization-service audit-logger]
  (let [form (form-store/fetch-latest-version form-id)]
    (if (> (:application-count form) 0)
      (throw (user-feedback-exception "Lomakkeen poisto estetty. Lomakkeella on hakemuksia."))
      (check-edit-authorization
        form
        session
        tarjonta-service
        organization-service
        (fn []
          (form-store/create-form-or-increment-version!
            (assoc form :deleted true)
            session
            audit-logger))))))

(defn- get-forms-as-ordinary-user
  [tarjonta-service authorized-organization-oids hakukohderyhma-oid]
  (filter #(form-editable-by-organizations? tarjonta-service authorized-organization-oids %)
          (form-store/get-all-forms hakukohderyhma-oid)))

(defn get-forms-for-editor [session tarjonta-service organization-service hakukohderyhma-oid include-closed?]
  {:forms (session-orgs/run-org-authorized
           session
           organization-service
           [:form-edit]
           (fn [] [])
           (fn [org-oids]
             (cond->> (get-forms-as-ordinary-user tarjonta-service org-oids hakukohderyhma-oid)

                      (not include-closed?)
                      (filter #(not (get-in % [:properties :closed] false)))

                      true
                      (map #(dissoc % :organization-oid))))
           (fn []
             (cond->> (form-store/get-all-forms hakukohderyhma-oid)

                      (not include-closed?)
                      (filter #(not (get-in % [:properties :closed] false)))

                      true
                      (map #(dissoc % :organization-oid)))))})

(defn update-form-lock [form-id operation session tarjonta-service organization-service audit-logger]
  (let [latest-version  (form-store/fetch-form form-id)
        previous-locked (:locked latest-version)
        lock?           (= "close" operation)
        updated-form    (merge latest-version
                               (if lock?
                                 {:locked "now()" :locked-by (-> session :identity :oid)}
                                 {:locked nil :locked-by nil}))]
    (check-lock-authorization latest-version session tarjonta-service latest-version)
    (if (or (and lock? (some? previous-locked))
            (and (not lock?) (nil? previous-locked)))
      (throw (user-feedback-exception "Lomakkeen sisältö on muuttunut. Lataa sivu uudelleen."))
      (select-keys (post-form updated-form session tarjonta-service organization-service audit-logger)
                   [:locked :id]))))
