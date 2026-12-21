(ns ataru.applications.application-store
  (:require [ataru.application.application-states :as application-states]
            [cheshire.core :as json]
            [ataru.application.option-visibility :refer [visibility-checker]]
            [ataru.application.review-states :as application-review-states]
            [ataru.component-data.base-education-module-higher :as higher-module]
            [ataru.component-data.kk-application-payment-module :as payment-module]
            [ataru.component-data.koski-tutkinnot-module :as ktm]
            [ataru.db.db :as db]
            [ataru.koodisto.koodisto-codes :refer [finland-country-code]]
            [ataru.dob :as dob]
            [ataru.forms.form-store :as forms]
            [ataru.kk-application-payment.kk-application-payment-permit-check-store :as permit-check-store]
            [ataru.koodisto.koodisto :as koodisto]
            [ataru.log.audit-log :as audit-log]
            [ataru.util :refer [answers-by-key] :as util]
            [ataru.tutkinto.tutkinto-util :as tutkinto-util]
            [ataru.selection-limit.selection-limit-service :as selection-limit]
            [ataru.util.random :as crypto]
            [ataru.tarjonta-service.tarjonta-parser :as tarjonta-parser]
            [camel-snake-kebab.core :refer [->snake_case ->kebab-case-keyword ->camelCase]]
            [camel-snake-kebab.extras :refer [transform-keys]]
            [clojure.set]
            [clojure.string]
            [ataru.time :as time]
            [ataru.time.coerce :as c]
            [clojure.java.jdbc :as jdbc]
            [taoensso.timbre :as log]
            [ataru.applications.application-store-queries :as queries]
            [ataru.applications.application-util :as application-util]
            [ataru.applications.toinenaste-util :as toinenaste-util]
            [ataru.config.core :refer [config]]
            [clojure.edn :as edn])
  (:import [java.time
            LocalDateTime]
           [org.postgresql.util
            PGobject
            PSQLException]
           java.time.format.DateTimeFormatter))

(defn- exec-db
  [ds-key query params]
  (db/exec ds-key query params))

(defn- get-datasource
  []
  {:connection
   {:datasource (db/get-datasource :db)}})

(def ^:private ->kebab-case-kw (partial transform-keys ->kebab-case-keyword))

(defn- find-value-from-answers [key answers]
  (:value (first (filter #(= key (:key %)) answers))))

(defn unwrap-application
  [application]
  (when application
    (assoc (->kebab-case-kw (dissoc application :content))
           :answers
           (-> application :content :answers))))

(defn- application-exists-with-secret-tx?
  "NB: takes into account also expired secrets"
  [hakija-secret connection]
  (let [application-count (->> (queries/yesql-get-application-count-for-secret {:secret hakija-secret} connection)
                               (first)
                               :count)]
    (pos? application-count)))

(defn application-exists-with-secret?
  "NB: takes into account also expired secrets"
  [hakija-secret]
  (application-exists-with-secret-tx? hakija-secret (get-datasource)))

(defn get-application-language-by-secret
  "NB: takes into account also expired secrets"
  [hakija-secret]
  (-> (exec-db :db queries/yesql-get-latest-application-language-by-any-version-of-secret {:secret hakija-secret})
      (first)
      :lang))

(def unique-violation "23505")

(defn add-new-secret-to-application-in-tx
  [connection application-key]
  (loop []
    (let [secret     (crypto/url-part 34)
          collision? (try
                       (queries/yesql-add-application-secret<! {:application_key application-key
                                                                :secret          secret}
                                                               {:connection connection})
                       false
                       (catch PSQLException e
                         (if (= unique-violation (.getSQLState e))
                           true
                           (throw e))))]
      (if collision?
        (do (log/warn "Application secret collision")
            (recur))
        secret))))

(defn add-new-koski-tutkinnot-for-application
  [application-key tutkinnot]
  (jdbc/with-db-transaction [conn {:datasource (db/get-datasource :db)}]
      (queries/yesql-add-koski-tutkinnot<! {:application_key application-key
                                            :tutkinnot (json/generate-string {:tutkinnot tutkinnot})}
                                           {:connection conn})))

(defn koski-tutkinnot-for-application [application-key]
  (:tutkinnot (:tutkinnot (first (exec-db :db queries/yesql-get-koski-tutkinnot-for-application {:key application-key})))))

(defn- intersect?
  [set1 set2]
  (not-empty (clojure.set/intersection set1 set2)))

(defn hakukohde-oids-for-attachment-review
  [attachment-field hakutoiveet fields-by-id ylioppilastutkinto? excluded-attachment-ids-when-yo-and-jyemp]
  (let [belongs-tos (loop [field       attachment-field
                           belongs-tos []]
                      (if (some? field)
                        (recur (some->> (or (:followup-of field)
                                            (:children-of field))
                                        keyword
                                        (get fields-by-id))
                               (conj belongs-tos
                                     (set (concat (:belongs-to-hakukohteet field)
                                                  (:belongs-to-hakukohderyhma field)))))
                        belongs-tos))
        jyemp?      (and ylioppilastutkinto?
                         (contains? excluded-attachment-ids-when-yo-and-jyemp (:id attachment-field)))]
    (if (not-empty hakutoiveet)
      (->> hakutoiveet
           (filter #(and (not (and jyemp? (:jos-ylioppilastutkinto-ei-muita-pohjakoulutusliitepyyntoja? %)))
                         (every? (fn [belongs-to]
                                   (or (empty? belongs-to)
                                       (contains? belongs-to (:oid %))
                                       (intersect? belongs-to (set (:hakukohderyhmat %)))))
                                 belongs-tos)))
           (map :oid))
      ["form"])))

(defn- create-attachment-reviews
  [attachment-field answer old-answer update? application-key hakutoiveet fields-by-id ylioppilastutkinto? excluded-attachment-ids-when-yo-and-jyemp]
  (let [value-changed? (and update?
                            (not= old-answer answer))
        review-base    {:application_key application-key
                        :attachment_key  (:id attachment-field)
                        :state           (if (or (empty? answer)
                                                 (and (or (vector? (first answer)) (nil? (first answer)))
                                                      (every? empty? answer)))
                                           "attachment-missing"
                                           "not-checked")
                        :updated?        value-changed?}]
    (map #(assoc review-base :hakukohde %)
         (hakukohde-oids-for-attachment-review attachment-field hakutoiveet fields-by-id ylioppilastutkinto? excluded-attachment-ids-when-yo-and-jyemp))))

(defn- followup-option-selected?
  [field parent-field fields answers]
  (let [parent-value (get-in answers [(keyword (:id parent-field)) :value])]
    (cond
      (ktm/is-tutkinto-configuration-component? parent-field)
      (tutkinto-util/tutkinto-option-selected field fields answers)
      :else
      (->>  (:options parent-field)
            (filter (visibility-checker parent-field parent-value))
            (some #(= (:option-value field) (:value %)))
            boolean))))

(defn filter-visible-attachments
  [answers fields fields-by-id]
  (filter (fn [field]
            (and (= "attachment" (:fieldType field))
                 (-> field :params :hidden not)
                 (-> field :hidden not)
                 (loop [followup field]
                   (cond (:children-of followup)
                         (recur (get fields-by-id (keyword (:children-of followup))))
                         (:followup-of followup)
                         (followup-option-selected? followup
                                                    (get fields-by-id (keyword (:followup-of followup)))
                                                    fields
                                                    answers)
                         :else
                         true))))
          fields))

(defn- ylioppilastutkinto? [answers-by-key]
  (boolean (some #(or (= "pohjakoulutus_yo" %)
                      (= "pohjakoulutus_yo_ammatillinen" %)
                      (= "pohjakoulutus_yo_kansainvalinen_suomessa" %)
                      (= "pohjakoulutus_yo_ulkomainen" %))
                 (get-in answers-by-key [:higher-completed-base-education :value]))))

(defn create-application-attachment-reviews
  [application-key visible-attachments answers-by-key old-answers applied-hakukohteet update? fields-by-id excluded-attachment-ids-when-yo-and-jyemp]
  (let [ylioppilastutkinto? (ylioppilastutkinto? answers-by-key)]
    (mapcat (fn [attachment]
              (let [attachment-key (-> attachment :id keyword)
                    answer         (-> answers-by-key attachment-key :value)
                    old-answer     (-> old-answers attachment-key :value)]
                (create-attachment-reviews attachment
                                           answer
                                           old-answer
                                           update?
                                           application-key
                                           applied-hakukohteet
                                           fields-by-id
                                           ylioppilastutkinto?
                                           excluded-attachment-ids-when-yo-and-jyemp)))
            visible-attachments)))

(defn delete-orphan-attachment-reviews
  [application-key reviews connection]
  (queries/yesql-delete-application-attachment-reviews!
   {:application_key                            application-key
    :attachment_key_and_applied_hakukohde_array (->> reviews
                                                     (map (fn [review]
                                                            [(:attachment_key review) (:hakukohde review)]))
                                                     (json/generate-string))}
   connection))

(defn store-reviews [reviews connection]
  (doseq [review reviews]
    ((if (:updated? review)
       queries/yesql-update-attachment-hakukohde-review!
       queries/yesql-save-attachment-review!)
     (assoc (dissoc review :updated?)
            :modified_time (or (:modified_time review) (time/now))) connection)))

(defn- with-inherited-kk-application-payment-attachment-states
  "Hakukohteet added to the application inherit the latest state of each kk application payment module attachment
   reviewed for the previous hakukohteet of the application, unless the attachment itself was changed. A review left
   from an earlier time the hakukohde was applied to is replaced. The modified time is inherited as well, so that the
   inherited review is not taken for a newly delivered attachment."
  [reviews existing-reviews {:keys [added-hakukohde-oids previous-hakukohde-oids]}]
  (let [added-oids           (set added-hakukohde-oids)
        previous-oids        (set previous-hakukohde-oids)
        latest-by-attachment (->> existing-reviews
                                  (filter #(contains? previous-oids (:hakukohde %)))
                                  (group-by :attachment_key)
                                  (map (fn [[attachment-key attachment-reviews]]
                                         [attachment-key (last (sort-by :modified_time attachment-reviews))]))
                                  (into {}))]
    (map (fn [review]
           (if-let [inherited (and (not (:updated? review))
                                   (contains? added-oids (:hakukohde review))
                                   (contains? payment-module/sync-triggering-kk-application-payment-attachment-keys
                                              (:attachment_key review))
                                   (get latest-by-attachment (:attachment_key review)))]
             (do (log/info "Inheriting attachment review" (:state inherited) "for application" (:application_key review)
                           ", attachment" (:attachment_key review) ", hakukohde" (:hakukohde review))
                 (assoc review
                        :state (:state inherited)
                        :modified_time (:modified_time inherited)
                        ; Stored over a review possibly left from an earlier time the hakukohde was applied to
                        :updated? true))
             review))
         reviews)))

(defn- create-attachment-hakukohde-reviews-for-application
  [application applied-hakukohteet old-answers form update? inheritance connection]
  (let [flat-form-content                         (-> form :content util/flatten-form-fields)
        fields-by-id                              (util/form-fields-by-id form)
        excluded-attachment-ids-when-yo-and-jyemp (higher-module/non-yo-attachment-ids form)
        answers-by-key                            (-> application :content :answers util/answers-by-key)
        visible-attachments                       (filter-visible-attachments answers-by-key flat-form-content fields-by-id)
        reviews                                   (cond-> (create-application-attachment-reviews
                                                            (:key application)
                                                            visible-attachments
                                                            answers-by-key
                                                            old-answers
                                                            applied-hakukohteet
                                                            update?
                                                            fields-by-id
                                                            excluded-attachment-ids-when-yo-and-jyemp)
                                                    (seq (:added-hakukohde-oids inheritance))
                                                    (with-inherited-kk-application-payment-attachment-states
                                                      (queries/yesql-get-application-attachment-reviews
                                                        {:application_key (:key application)}
                                                        connection)
                                                      inheritance))]
    (store-reviews reviews connection)
    (when update?
      (delete-orphan-attachment-reviews (:key application)
                                        reviews
                                        connection))))

(defn- add-new-application-version
  "Add application and also initial metadata (event for receiving application, and initial review record)"
  [application create-new-secret? applied-hakukohteet old-answers form update? inheritance conn oppija-session]
  (let [connection           {:connection conn}
        answers              (:answers application)
        application-to-store {:form_id          (:form application)
                              :key              (:key application)
                              :lang             (:lang application)
                              :preferred_name   (find-value-from-answers "preferred-name" answers)
                              :last_name        (find-value-from-answers "last-name" answers)
                              :ssn              (find-value-from-answers "ssn" answers)
                              :dob              (dob/str->dob (find-value-from-answers "birth-date" answers))
                              :email            (find-value-from-answers "email" answers)
                              :hakukohde        (or (:hakukohde application) [])
                              :haku             (:haku application)
                              :content          {:answers answers}
                              :person_oid       (:person-oid application)
                              ; Istunnon avain on kirjautumistunniste ja selaimen tunniste tarvitaan vain istunnon
                              ; tarkistukseen, joten niitä ei tallenneta hakemukselle. Ilman istuntoa (myös tyhjä
                              ; istunto) tallennetaan aina {:session nil}.
                              :tunnistautuminen {:session (some-> oppija-session
                                                                  not-empty
                                                                  (dissoc :key)
                                                                  (cond-> (contains? oppija-session :data)
                                                                    (update :data dissoc :user-agent)))}}
        new-application      (if (contains? application :key)
                               (queries/yesql-add-application-version<! application-to-store connection)
                               (queries/yesql-add-application<! application-to-store connection))
        add-answers-args     {:application_id (:id new-application)
                              :answers        (doto (new PGobject)
                                                (.setType "jsonb")
                                                (.setValue (json/generate-string answers)))}]
    (queries/yesql-add-application-answers! add-answers-args connection)
    (queries/yesql-add-application-multi-answers! add-answers-args connection)
    (queries/yesql-add-application-multi-answer-values! add-answers-args connection)
    (queries/yesql-add-application-group-answers! add-answers-args connection)
    (queries/yesql-add-application-group-answer-groups! add-answers-args connection)
    (queries/yesql-add-application-group-answer-values! add-answers-args connection)
    (create-attachment-hakukohde-reviews-for-application new-application applied-hakukohteet old-answers form update? inheritance {:connection conn})
    (when create-new-secret?
      (add-new-secret-to-application-in-tx conn (:key new-application)))
    (unwrap-application new-application)))

(defn- get-latest-version-and-lock-for-update [secret conn]
  (if-let [application (first (queries/yesql-get-latest-version-by-secret-lock-for-update {:secret secret} {:connection conn}))]
    (unwrap-application application)
    (throw (ex-info "No existing form found when updating" {:secret secret}))))

;; Oppijan ja virkailijan sessiopohjainen muokkaus. Kutsujan vastuulla on tarkistaa ennen tätä, että
;; hakemus kuuluu kirjautuneelle oppijalle tai virkailijalla on siihen oikeus.
(defn- get-latest-version-by-key-and-lock-for-update [application-key conn]
  (if-let [application (first (queries/yesql-get-latest-version-by-key-lock-for-update {:application_key application-key} {:connection conn}))]
    (unwrap-application application)
    (throw (ex-info "No existing application found when updating by oppija session" {:application-key application-key}))))

(defn- get-latest-version-for-virkailija-edit-and-lock-for-update [virkailija-secret conn]
  (if-let [application (first (queries/yesql-get-latest-version-by-virkailija-secret-lock-for-update {:virkailija_secret virkailija-secret} {:connection conn}))]
    (unwrap-application application)
    (throw (ex-info "No existing form found when updating as virkailija" {:virkailija-secret virkailija-secret}))))

(defn- get-latest-version-for-virkailija-edit-and-lock-for-rewrite [virkailija-secret conn]
  (if-let [application (first (queries/yesql-get-latest-version-by-virkailija-secret-lock-for-rewrite {:virkailija_secret virkailija-secret} {:connection conn}))]
    (unwrap-application application)
    (throw (ex-info "No existing form found when rewriting as virkailija" {:virkailija-secret virkailija-secret}))))

(defn- get-virkailija-oid-for-update-secret
  [conn secret]
  (->> (jdbc/query conn ["SELECT virkailija_oid
                          FROM virkailija_update_secrets
                          WHERE secret = ?"
                         secret])
       first
       :virkailija_oid))

(defn- get-virkailija-oid-for-rewrite-secret
  [conn secret]
  (->> (jdbc/query conn ["SELECT virkailija_oid
                          FROM virkailija_rewrite_secrets
                          WHERE secret = ?"
                         secret])
       first
       :virkailija_oid))

(defn- get-virkailija-oid-for-create-secret
  [conn secret]
  (->> (jdbc/query conn ["SELECT virkailija_oid
                          FROM virkailija_create_secrets
                          WHERE secret = ?"
                         secret])
       first
       :virkailija_oid))

(defn- trim-and-remove-null-bytes-from-value
  [value]
  (cond (string? value)
        (clojure.string/replace (clojure.string/trim value) "\u0000" "")
        (sequential? value)
        (mapv trim-and-remove-null-bytes-from-value value)
        (map? value)
        (zipmap (keys value) (map trim-and-remove-null-bytes-from-value (vals value)))
        :else
        value))

(defn- remove-null-bytes-from-answer
  [answer]
  (trim-and-remove-null-bytes-from-value answer))

(defn add-application [new-application applied-hakukohteet form session audit-logger oppija-session]
  (jdbc/with-db-transaction [conn {:datasource (db/get-datasource :db)}]
    (let [selection-id                         (:selection-id new-application)
          virkailija-session-edit              (:virkailija-session-edit new-application)
          virkailija-oid                       (or (:oid virkailija-session-edit)
                                                   (when-let [secret (:virkailija-secret new-application)]
                                                     (get-virkailija-oid-for-create-secret conn secret)))
          {:keys [id key] :as new-application} (add-new-application-version
                                                (update new-application :answers (partial mapv remove-null-bytes-from-answer))
                                                true
                                                applied-hakukohteet
                                                nil
                                                form
                                                false
                                                nil
                                                conn
                                                oppija-session)
          connection                           {:connection conn}]
      (audit-log/log audit-logger
                     {:new       new-application
                      :operation audit-log/operation-new
                      :session   session
                      :oid       virkailija-oid
                      :id        {:email (util/extract-email new-application)}})
      (queries/yesql-add-application-event<! {:application_key          key
                                              :event_type               (if (some? virkailija-oid)
                                                                          "received-from-virkailija"
                                                                          "received-from-applicant")
                                              :new_review_state         nil
                                              :virkailija_oid           virkailija-oid
                                              :virkailija_organizations (:organizations virkailija-session-edit)
                                              :hakukohde                nil
                                              :review_key               nil}
                                             connection)
      (queries/yesql-add-application-review! {:application_key key
                                              :state           application-review-states/initial-application-review-state}
                                             connection)

      (selection-limit/permanent-select-on-store-application key new-application selection-id form connection)

      {:id id :key key})))

(defn- form->form-id [{:keys [form] :as application}]
  (assoc (dissoc application :form) :form-id form))

(defn- application->loggable-form [{:keys [form] :as application}]
  (cond-> application
          (some? form)
          (form->form-id)))

(defn- auditlog-review-modify
  [review old-value session audit-logger]
  (audit-log/log audit-logger
                 {:new       review
                  :old       old-value
                  :id        {:applicationOid (:application_key review)
                              :hakukohdeOid   (:hakukohde review)
                              :requirement    (:requirement review)}
                  :session   session
                  :operation audit-log/operation-modify}))

(defn- attachment-file-ids
  [attachment-key answers]
  (set (get-in answers [(keyword attachment-key) :value])))

(defn- kk-application-payment-exempt-attachment-delivered?
  "True when some kk application payment exemption attachment answer contains a file that was not there before.
   Removing files only does not count as delivering an attachment."
  [old-answers new-answers]
  (some (fn [attachment-key]
          (seq (clojure.set/difference (attachment-file-ids attachment-key new-answers)
                                       (attachment-file-ids attachment-key old-answers))))
        payment-module/kk-application-payment-exempt-attachment-keys))

(defn- reset-exemption-not-verified-reviews
  "When the applicant delivers a new kk application payment exemption attachment, the payment obligation
   state 'exemption-not-verified' is returned to 'unreviewed' so that virkailija will review it again."
  [application-key session audit-logger conn]
  (let [connection {:connection conn}]
    (doseq [existing-review (queries/yesql-get-application-hakukohde-reviews {:application_key application-key} connection)
            :when (and (= "kk-application-payment-obligation" (:requirement existing-review))
                       (= "exemption-not-verified" (:state existing-review)))
            :let [review-to-store {:application_key application-key
                                   :requirement     (:requirement existing-review)
                                   :state           "unreviewed"
                                   :hakukohde       (:hakukohde existing-review)
                                   :modified_time   (time/now)}]]
      (log/info "Changing kk-application-payment-obligation review from 'exemption-not-verified' to 'unreviewed' for application"
                application-key ", hakukohde" (:hakukohde existing-review))
      (auditlog-review-modify review-to-store existing-review session audit-logger)
      (queries/yesql-upsert-application-hakukohde-review! review-to-store connection)
      (queries/yesql-add-application-event<! {:application_key          application-key
                                              :event_type               "hakukohde-review-state-change"
                                              :new_review_state         (:state review-to-store)
                                              :review_key               (:requirement review-to-store)
                                              :hakukohde                (:hakukohde review-to-store)
                                              :virkailija_oid           nil
                                              :virkailija_organizations nil}
                                             connection))))

(defn- merge-applications [new-application old-application]
  (merge new-application
         (select-keys old-application [:key :haku :person-oid :secret])))

(defn- not-blank? [x]
  (not (clojure.string/blank? x)))

(declare save-application-hakukohde-review-in-tx)

(defn- inherit-kk-application-payment-obligation-reviews
  "Hakukohteet added to the application inherit the latest kk application payment obligation review of the previous
   hakukohteet of the application, with its modified time. A review left from an earlier time the hakukohde was
   applied to is replaced, and only its modified time is updated when the state is the same."
  [conn application-key {:keys [added-hakukohde-oids previous-hakukohde-oids]} audit-logger]
  (let [previous-oids      (set previous-hakukohde-oids)
        obligation-reviews (queries/yesql-get-application-hakukohde-reviews-by-requirement
                             {:application_key application-key
                              :requirement     "kk-application-payment-obligation"}
                             {:connection conn})
        reviews-by-oid     (into {} (map (juxt :hakukohde identity) obligation-reviews))]
    (when-let [inherited (->> obligation-reviews
                              (filter #(contains? previous-oids (:hakukohde %)))
                              (sort-by :modified_time)
                              last)]
      (doseq [hakukohde-oid added-hakukohde-oids]
        (log/info "Inheriting kk-application-payment-obligation review" (:state inherited) "for application"
                  application-key ", hakukohde" hakukohde-oid)
        (if (= (:state inherited) (:state (get reviews-by-oid hakukohde-oid)))
          (queries/yesql-upsert-application-hakukohde-review! {:application_key application-key
                                                               :requirement     "kk-application-payment-obligation"
                                                               :state           (:state inherited)
                                                               :hakukohde       hakukohde-oid
                                                               :modified_time   (:modified_time inherited)}
                                                              {:connection conn})
          (save-application-hakukohde-review-in-tx conn
                                                   application-key
                                                   hakukohde-oid
                                                   "kk-application-payment-obligation"
                                                   (:state inherited)
                                                   (:modified_time inherited)
                                                   {:user-agent "kk-application-payment-review-inheritance"}
                                                   audit-logger))))))

(declare add-application-event-in-tx save-application-hakukohde-review-in-tx)

(defn- remove-permit-checks-of-previous-document-option
  "Poistaa oleskelulupatarkastukset, jotka eivät koske hakijan valitseman dokumenttivaihtoehdon oleskelulupaliitettä,
   kun hakija tai virkailija vaihtaa vaihtoehtoa. Muuten edellisen vaihtoehdon tarkastus jäisi hakemukselle, vaikka
   sen liitettä ei enää ole.
   - Poisto kirjataan omana tapahtumanaan, eikä poistetun liitteen tarkastus periydy hakemukselle, vaikka hakija
     vaihtaisi takaisin (ks. kk-application-payment-permit-check-inheritance).
   - Jos poistettu tarkastus ratkaisi maksuvelvollisuuden (ks. payment-module/permit-check-decides-payment-obligation?),
     hakemuksen hakukohteiden tarkastettu maksuvelvollisuus palautetaan tarkastamattomaksi, jotta virkailija tarkastaa
     hakemuksen uudelleen. Liitteiden määräaikaa ei tarkisteta: määräajan jälkeen puuttuvat liitteet tekevät hakijasta
     maksuvelvollisen maksuvelvollisuuden tarkastuksesta riippumatta, joten nollaus vain palauttaa hakemuksen
     virkailijan tarkastettavaksi.
   - Hakemukselle jo jääneitä edellisen vaihtoehdon tarkastuksia ei poisteta, jos vaihtoehto ei muutu."
  [connection application-key hakukohteet old-answers new-answers virkailija-oid audit-session audit-logger]
  (let [option-key (keyword payment-module/kk-application-payment-choice-key)
        new-option (get-in new-answers [option-key :value])]
    (when (not= (get-in old-answers [option-key :value]) new-option)
      (permit-check-store/lock-permit-checks! connection application-key)
      (let [hakukohteet        (set hakukohteet)
            obligation-reviews (->> (queries/yesql-get-application-hakukohde-reviews {:application_key application-key}
                                                                                    {:connection connection})
                                    (map ->kebab-case-kw)
                                    (filter #(and (= "kk-application-payment-obligation" (:requirement %))
                                                  (contains? hakukohteet (:hakukohde %)))))
            removed            (permit-check-store/delete-other-permit-checks!
                                 connection
                                 application-key
                                 (get payment-module/kk-application-payment-residence-permit-attachment-key-by-option
                                      new-option))]
        (doseq [check removed]
        (log/info "Removing kk application payment permit check of attachment" (:attachment-key check)
                  "from application" application-key "as the document option changed")
        (add-application-event-in-tx connection
                                     {:application-key application-key
                                      :event-type      "kk-payment-permit-check-removed"
                                      :review-key      (:attachment-key check)
                                      :virkailija-oid  virkailija-oid}
                                     nil)
        (audit-log/log audit-logger
                       {:old       check
                        :id        {:applicationOid application-key
                                    :attachmentKey  (:attachment-key check)}
                        :session   audit-session
                        :operation audit-log/operation-delete}))
        (when (some #(payment-module/permit-check-decides-payment-obligation? % obligation-reviews) removed)
          (doseq [{:keys [hakukohde]} (filter #(= "reviewed" (:state %)) obligation-reviews)]
            (log/info "Changing kk-application-payment-obligation review to 'unreviewed' for application"
                      application-key ", hakukohde" hakukohde "as the deciding residence permit check was removed")
            (save-application-hakukohde-review-in-tx connection
                                                     application-key
                                                     hakukohde
                                                     "kk-application-payment-obligation"
                                                     "unreviewed"
                                                     (time/now)
                                                     audit-session
                                                     audit-logger)))))))

(defn- lock-application-key!
  "Lukitsee hakemuksen avaimen transaktion ajaksi ennen viimeisimmän version lukemista. Pelkkä rivilukko
   ei riitä: kysely valitsee viimeisimmän version ennen lukon odottamista, joten samanaikainen tallennus
   saisi edellisen tallennuksen jälkeen vanhan version, ja avatun version tarkistus menisi läpi tai
   tallennus kirjoittaisi edellisen yli. Lukko otetaan kaikissa tallennuspoluissa ennen rivilukkoa, joten
   polut odottavat toisiaan eivätkä lukitse toisiaan ristiin. Salaisuuksilla avain haetaan lukitsematta."
  [conn {:keys [secret virkailija-secret oppija-edit-key virkailija-session-edit] :as new-application}]
  (let [connection      {:connection conn}
        application-key (cond
                          (not-blank? oppija-edit-key)
                          oppija-edit-key

                          (some? virkailija-session-edit)
                          (:key new-application)

                          (not-blank? secret)
                          (:application_key (first (queries/yesql-get-application-key-for-any-version-of-secret
                                                     {:secret secret} connection)))

                          :else
                          (:application_key (first (queries/yesql-get-application-key-for-virkailija-secret
                                                     {:virkailija_secret virkailija-secret} connection))))]
    (when (not-blank? application-key)
      (queries/yesql-lock-application-key-for-update {:application_key application-key} connection))))

(defn update-application
  "Tallentaa hakemuksesta uuden version. Muokkaaja tunnistetaan hakijan salaisuudesta, virkailijan
   salaisuudesta tai sessiopohjaisessa muokkauksessa avaimista :oppija-edit-key ja :virkailija-session-edit,
   jotka hakemuspalvelu asettaa vasta tarkistettuaan oppijan tai virkailijan oikeuden hakemukseen."
  [{:keys [secret virkailija-secret oppija-edit-key virkailija-session-edit selection-id] :as new-application} applied-hakukohteet form session audit-logger oppija-session]
  {:pre [(or (not-blank? secret)
             (not-blank? virkailija-secret)
             (not-blank? oppija-edit-key)
             (some? virkailija-session-edit))]}
  (jdbc/with-db-transaction [conn {:datasource (db/get-datasource :db)}]
    (let [updated-by-applicant?            (or (not-blank? secret)
                                               (not-blank? oppija-edit-key))
          [virkailija-oid rewrite-secret?] (cond
                                             updated-by-applicant?
                                             [nil nil]

                                             (some? virkailija-session-edit)
                                             [(:oid virkailija-session-edit) (boolean (:rewrite? virkailija-session-edit))]

                                             :else
                                             (if-let [oid (get-virkailija-oid-for-rewrite-secret conn virkailija-secret)]
                                               [oid true]
                                               [(get-virkailija-oid-for-update-secret conn virkailija-secret) false]))
          _                                (lock-application-key! conn new-application)
          old-application                  (cond
                                             ; Uudelleenkirjoituksessa hakemuksen henkilö jätetään pois kuten
                                             ; salaisuuteen perustuvassa uudelleenkirjoituksessa.
                                             (some? virkailija-session-edit)
                                             (cond-> (get-latest-version-by-key-and-lock-for-update (:key new-application) conn)
                                               rewrite-secret? (dissoc :person-oid))

                                             rewrite-secret?
                                             (get-latest-version-for-virkailija-edit-and-lock-for-rewrite virkailija-secret conn)

                                             (not-blank? oppija-edit-key)
                                             (get-latest-version-by-key-and-lock-for-update oppija-edit-key conn)

                                             updated-by-applicant?
                                             (get-latest-version-and-lock-for-update secret conn)

                                             :else
                                             (get-latest-version-for-virkailija-edit-and-lock-for-update virkailija-secret conn))
          _                                (when (and (or (not-blank? oppija-edit-key)
                                                          (some? virkailija-session-edit))
                                                      (some? (:id new-application))
                                                      (not= (:id new-application) (:id old-application)))
                                             (throw (ex-info "Application has been modified after it was opened"
                                                             {:key   (or oppija-edit-key (:key new-application))
                                                              :cause :application-modified-after-opening})))
          old-answers                      (-> old-application :answers util/answers-by-key)
          new-answers                      (-> new-application :answers util/answers-by-key)
          hakukohteet                      (:hakukohde new-application)
          ; kk application payment reviews of the hakukohteet added to the application are inherited
          inheritance                      {:added-hakukohde-oids    (remove (set (:hakukohde old-application))
                                                                             (:hakukohde new-application))
                                            :previous-hakukohde-oids (:hakukohde old-application)}
          {:keys [id key] :as new-application} (add-new-application-version
                                                (merge-applications new-application old-application)
                                                updated-by-applicant?
                                                applied-hakukohteet
                                                old-answers
                                                form
                                                true
                                                inheritance
                                                conn
                                                oppija-session)]
      (inherit-kk-application-payment-obligation-reviews conn key inheritance audit-logger)
      (remove-permit-checks-of-previous-document-option conn key hakukohteet old-answers new-answers virkailija-oid
                                                        (if updated-by-applicant?
                                                          session
                                                          (assoc-in session [:identity :oid] virkailija-oid))
                                                        audit-logger)
      (log/info (str "Updating application with key "
                     (:key old-application)
                     (cond (not-blank? oppija-edit-key) " based on oppija session"
                           (some? virkailija-session-edit) " based on virkailija session"
                           :else " based on valid application secret")
                     ", retaining key" (when-not updated-by-applicant? " and secret") " from previous version"))
      (queries/yesql-add-application-event<! {:application_key          key
                                              :event_type               (if updated-by-applicant?
                                                                          "updated-by-applicant"
                                                                          "updated-by-virkailija")
                                              :new_review_state         nil
                                              :virkailija_oid           virkailija-oid
                                              :virkailija_organizations (:organizations virkailija-session-edit)
                                              :hakukohde                nil
                                              :review_key               nil}
                                             {:connection conn})

      (selection-limit/permanent-select-on-store-application key new-application selection-id form {:connection conn})

      (when (and updated-by-applicant?
                 (kk-application-payment-exempt-attachment-delivered? old-answers new-answers))
        (reset-exemption-not-verified-reviews key session audit-logger conn))

      (audit-log/log audit-logger
                     {:new       (application->loggable-form new-application)
                      :old       (application->loggable-form old-application)
                      :operation audit-log/operation-modify
                      :session   (if updated-by-applicant?
                                   session
                                   (assoc-in session [:identity :oid] virkailija-oid))
                      ; Sessiopohjaisessa muokkauksessa kirjataan muokkaajaksi kirjautunut oppija.
                      :oid       (when (not-blank? oppija-edit-key)
                                   (get-in oppija-session [:data :person-oid]))
                      :id        {:applicationOid key}})
      {:id id :key key})))

(defn- str->name-query-value
  [name]
  (->> (-> name
           (clojure.string/replace #"[&\|!<>:*]" "")
           (clojure.string/split #"\s+"))
       (remove clojure.string/blank?)
       (map #(str % ":*"))
       (clojure.string/join " & ")))

(defn- to-sql-array [s connection type]
  (.createArrayOf (:connection connection) type (to-array s)))

(defn- query->ensisijainen-hakukohde-snip
  [connection query]
  (queries/ensisijainen-hakukohde-snip
   (cond-> {:ensisijainen-hakukohde
            (to-sql-array (:ensisijainen-hakukohde query) connection "varchar")}
           (seq (:ensisijaisesti-hakukohteissa query))
           (assoc :ensisijaisesti-hakukohteissa
                  (to-sql-array (:ensisijaisesti-hakukohteissa query) connection "varchar")))))

(defn- query->attachment-snip
  [connection query]
  (let [[field-key states] (first (:attachment-review-states query))]
    (queries/attachment-snip
     (cond-> {:attachment-key field-key}

             (seq states)
             (assoc :states (to-sql-array states connection "varchar"))

             (or (seq (:ensisijainen-hakukohde query))
                 (seq (:hakukohde query)))
             (assoc :hakukohde (to-sql-array
                                (or (seq (:ensisijainen-hakukohde query))
                                    (seq (:hakukohde query)))
                                connection
                                "varchar"))))))

(defn- query->edited-hakutoiveet-snip
  [query]
  (let [only-edited? (:edited-hakutoiveet query)]
    (queries/edited-hakutoiveet-snip
      (when only-edited? {:only-edited true}))))

(defn- query->option-answers-snip
  [connection query]
  (let [option-answers (first (:option-answers query))]
    (queries/option-answers-snip
     (cond-> {:key (:key option-answers)}

             (true? (:use-original-question option-answers))
             (assoc :original-question true)

             (true? (:use-original-followup option-answers))
             (assoc :original-followup true)

             (some? (:hakukohde query))
             (assoc :hakukohde (to-sql-array (:hakukohde query) connection "varchar"))

             (seq (:options option-answers))
             (assoc :options (to-sql-array (:options option-answers) connection "varchar"))))))

(defn- sort->offset-snip
  [sort]
  (queries/offset-snip
   (merge {:order-by (:order-by sort)
           :order    (if (= "asc" (:order sort)) ">" "<")}
          (:offset sort))))

(defn- sort->order-by-snip
  [sort]
  (queries/order-by-snip
   {:order-by (:order-by sort)
    :order    (if (= "asc" (:order sort)) "ASC" "DESC")}))

(defn query->db-query
  [connection query sort]
  (let [query (cond-> (assoc query :order-by-snip (sort->order-by-snip sort))

                      (contains? query :name)
                      (update :name str->name-query-value)

                      (seq (:hakukohde query))
                      (update :hakukohde to-sql-array connection "varchar")

                      (seq (:ensisijainen-hakukohde query))
                      (assoc :ensisijainen-hakukohde-snip (query->ensisijainen-hakukohde-snip connection query))

                      (contains? query :attachment-review-states)
                      (assoc :attachment-snip (query->attachment-snip connection query))

                      (contains? query :edited-hakutoiveet)
                      (assoc :edited-hakutoiveet-snip (query->edited-hakutoiveet-snip query))

                      (contains? query :option-answers)
                      (assoc :option-answers-snip (query->option-answers-snip connection query))

                      (contains? sort :offset)
                      (assoc :offset-snip (sort->offset-snip sort)))]
    (queries/get-application-list-sqlvec query)))

(defn get-application-heading-list
  [query sort]
  (jdbc/with-db-connection [connection {:datasource (db/get-datasource :db)}]
    (let [db-query (query->db-query connection query sort)]
      (try
        (jdbc/query connection db-query)
        (catch Exception e
          (log/error e "Virhe suoritettaessa tietokantakyselyä '" db-query "'")
          (throw e))))))

(defn get-full-application-list-by-person-oid-for-omatsivut-and-refresh-old-secrets
  [person-oid]
  (jdbc/with-db-transaction [conn {:datasource (db/get-datasource :db)}]
    (->> (queries/yesql-get-application-list-by-person-oid-for-omatsivut
          {:person_oid             person-oid
           :secret_link_valid_days (-> config :public-config :secret-link-valid-days)}
          {:connection conn})
         ->kebab-case-kw
         (mapv #(if (nil? (:secret %))
                  (do (log/info "Refreshing secret for application" (:key %))
                      (assoc % :secret (add-new-secret-to-application-in-tx conn (:key %))))
                  %)))))

(defn get-applications-persons-and-hakukohteet
  [haku]
  (exec-db :db queries/yesql-applications-person-and-hakukohteet-by-haku {:haku haku}))

(defn get-ensisijainen-applications-counts-for-haku
  [haku-oid]
  (exec-db :db queries/yesql-get-ensisijaisesti-hakeneet-counts {:haku_oid haku-oid}))

(defn- unwrap-onr-application
  [{:keys [key haku form email content person_oid]}]
  (let [answers (answers-by-key (:answers content))]
    {:oid          key
     :henkiloOid   person_oid
     :haku         haku
     :form         form
     :kansalaisuus (-> answers :nationality :value flatten)
     :aidinkieli   (-> answers :language :value)
     :matkapuhelin (-> answers :phone :value)
     :email        email
     :lahiosoite   (-> answers :address :value)
     :postinumero  (-> answers :postal-code :value)
     :passinNumero (-> answers :passport-number :value)
     :idTunnus     (-> answers :national-id-number :value)}))

(defn onr-applications [person-oids]
  (->> (exec-db :db queries/yesql-onr-applications {:person_oids person-oids})
       (map unwrap-onr-application)))

(defn has-ssn-applied [haku-oid ssn]
  (->> (exec-db :db queries/yesql-has-ssn-applied {:haku_oid haku-oid
                                                   :ssn      ssn})
       first
       ->kebab-case-kw))

(defn has-eidas-applied [haku-oid eidas-id]
  (->> (exec-db :db queries/yesql-has-eidas-applied {:haku_oid haku-oid
                                                     :eidas_id eidas-id})
       first
       ->kebab-case-kw))

(defn has-email-applied [haku-oid email]
  (->> (exec-db :db queries/yesql-has-email-applied {:haku_oid haku-oid
                                                     :email    email})
       first
       ->kebab-case-kw))

(defn get-application-review-notes [application-key]
  (->> (exec-db :db queries/yesql-get-application-review-notes {:application_key application-key})
       (map ->kebab-case-kw)
       (map util/remove-nil-values)))

(defn get-application-review [application-key]
  (->> (exec-db :db queries/yesql-get-application-review {:application_key application-key})
       (map ->kebab-case-kw)
       (first)))

(defn get-application-reviews-by-keys [application-keys]
  (map ->kebab-case-kw
       (exec-db :db queries/yesql-get-application-reviews-by-keys {:application_keys application-keys})))

(defn get-application-review-notes-by-keys [application-keys]
  (map ->kebab-case-kw
       (exec-db :db queries/yesql-get-application-review-notes-by-keys {:application_keys application-keys})))

(defn get-application [application-id]
  (unwrap-application (first (exec-db :db queries/yesql-get-application-by-id {:application_id application-id}))))

(defn get-not-inactivated-application [application-id]
  (unwrap-application (first (exec-db :db queries/yesql-get-not-inactivated-application-by-id {:application_id application-id}))))

(defn get-latest-application-by-key-in-tx
  [connection application-key]
  (-> (queries/yesql-get-latest-application-by-key
       {:application_key application-key}
       {:connection connection})
      first
      unwrap-application))

(defn get-latest-application-by-key [application-key]
  (jdbc/with-db-transaction [connection {:datasource (db/get-datasource :db)}]
    (dissoc (get-latest-application-by-key-in-tx connection application-key)
            :secret
            :application-hakukohde-reviews)))




(defn post-process-application-attachments [koodisto-cache
                                            tarjonta-service
                                            organization-service
                                            ohjausparametrit-service
                                            application-key
                                            audit-logger
                                            session]
  (jdbc/with-db-transaction
    [conn {:datasource (db/get-datasource :db)}]
    (let [application (get-latest-application-by-key-in-tx conn application-key)
          answers              (:answers application)
          application-to-store {:form_id        (:form application)
                                :key            (:key application)
                                :lang           (:lang application)
                                :preferred_name (find-value-from-answers "preferred-name" answers)
                                :last_name      (find-value-from-answers "last-name" answers)
                                :ssn            (find-value-from-answers "ssn" answers)
                                :dob            (dob/str->dob (find-value-from-answers "birth-date" answers))
                                :email          (find-value-from-answers "email" answers)
                                :hakukohde      (or (:hakukohde application) [])
                                :haku           (:haku application)
                                :content        {:answers answers}
                                :person_oid     (:person-oid application)}
          old-answers         nil
          update?             false
          form                (forms/get-form-by-application application-to-store)
          tarjonta-info       (when (:haku application)
                                (tarjonta-parser/parse-tarjonta-info-by-haku
                                  koodisto-cache
                                  tarjonta-service
                                  organization-service
                                  ohjausparametrit-service
                                  (:haku application)))
          hakukohteet         (get-in tarjonta-info [:tarjonta :hakukohteet])
          applied-hakukohteet (filter #(contains? (set (:hakukohde application)) (:oid %)) hakukohteet)]
      (audit-log/log audit-logger
                     {:new       application
                      :operation audit-log/operation-modify
                      :session   session
                      :id        {:email (util/extract-email application)}})
      (create-attachment-hakukohde-reviews-for-application
        application-to-store applied-hakukohteet old-answers form update? nil {:connection conn}))))

(defn get-application-hakukohde-reviews
  [application-key]
  (->> (exec-db :db queries/yesql-get-application-hakukohde-reviews {:application_key application-key})
       (mapv ->kebab-case-kw)
       (mapv util/remove-nil-values)))

(defn get-application-hakukohde-reviews-by-requirement
  [application-key requirement]
  (->> (exec-db :db queries/yesql-get-application-hakukohde-reviews-by-requirement {:application_key application-key
                                                                                    :requirement     requirement})
       (mapv ->kebab-case-kw)
       (mapv util/remove-nil-values)))

(defn get-application-attachment-reviews
  ([application-key]
   (get-application-attachment-reviews application-key true))
  ([application-key without-modified-time?]
   (cond->> (mapv ->kebab-case-kw (exec-db :db queries/yesql-get-application-attachment-reviews {:application_key application-key}))
            without-modified-time? (map #(dissoc % :modified-time)))))

(defn get-attachment-reviews-for-applications [application-keys]
  (let [reviews (db/exec :db queries/yesql-get-attachment-reviews-for-applications {:application_keys application-keys})]
    (group-by :application_key reviews)))

(defn get-latest-application-by-secret [secret]
  (when-let [application (->> (exec-db :db
                                       queries/yesql-get-latest-application-by-secret
                                       {:secret                 secret
                                        :secret_link_valid_days (-> config :public-config :secret-link-valid-days)})
                              (first)
                              (unwrap-application))]
    (-> application
        (assoc :state (-> (:key application) get-application-review :state))
        (assoc :application-hakukohde-reviews (get-application-hakukohde-reviews (:key application))))))

(defn get-latest-application-for-virkailija-edit [virkailija-secret]
  (when-let [application (->> (exec-db :db queries/yesql-get-latest-application-by-virkailija-secret {:virkailija_secret virkailija-secret})
                              (first)
                              (unwrap-application))]
    (assoc application :state (-> (:key application) get-application-review :state))))

(defn get-latest-application-for-virkailija-rewrite-edit [virkailija-secret]
  (when-let [application (->> (exec-db :db queries/yesql-get-latest-application-by-virkailija-rewrite-secret {:virkailija_secret virkailija-secret})
                              (first)
                              (unwrap-application))]
    (assoc application :state (-> (:key application) get-application-review :state))))

(defn get-application-owner-info
  "Hakemuksen omistajuuden tarkistukseen tarvittavat tiedot: viimeisimmän version henkilö-oid ja
   hetu sekä ensimmäisen version tunnistautumistapa ja eIDAS-tunniste."
  [application-key]
  (some->> (exec-db :db queries/yesql-get-application-owner-info-by-key {:application_key application-key})
           first
           ->kebab-case-kw))

(defn get-latest-application-by-key-for-edit
  "Hakemuksen viimeisin versio oppijan tai virkailijan sessiopohjaista muokkausta varten. Kutsujan
   vastuulla on tarkistaa oppijan tai virkailijan oikeus hakemukseen."
  [application-key]
  (when-let [application (->> (exec-db :db
                                       queries/yesql-get-latest-application-by-key-for-edit
                                       {:application_key application-key})
                              (first)
                              (unwrap-application))]
    (-> application
        (assoc :state (-> (:key application) get-application-review :state))
        (assoc :application-hakukohde-reviews (get-application-hakukohde-reviews (:key application))))))

(defn get-latest-version-of-application-for-edit
  [rewrite? {:keys [key secret virkailija-secret oppija-edit-key virkailija-session-edit]}]
  (cond
    (some? virkailija-session-edit)
    (cond-> (get-latest-application-by-key-for-edit key)
      rewrite? (dissoc :person-oid))

    oppija-edit-key
    (get-latest-application-by-key-for-edit oppija-edit-key)

    secret
    (get-latest-application-by-secret secret)
    rewrite?
    (get-latest-application-for-virkailija-rewrite-edit virkailija-secret)
    :else
    (get-latest-application-for-virkailija-edit virkailija-secret)))

(defn get-latest-application-secret
  []
  (:secret (first (->> (exec-db :db queries/yesql-get-latest-application-secret {})))))

(defn alter-application-hakukohteet-with-secret
  [secret hakukohteet answers]
  (jdbc/with-db-transaction [connection {:datasource (db/get-datasource :db)}]
    (queries/yesql-set-application-hakukohteet-by-secret!
     {:secret    secret
      :hakukohde hakukohteet
      :content   {:answers answers}}
     {:connection connection})
    (queries/yesql-delete-application-hakukohteet-answer-values-by-secret!
     {:secret secret}
     {:connection connection})
    (queries/yesql-insert-application-hakukohteet-answer-values-by-secret!
     {:secret      secret
      :hakukohteet (doto (new PGobject)
                     (.setType "jsonb")
                     (.setValue (json/generate-string hakukohteet)))}
     {:connection connection})))

(defn add-new-secret-to-application
  [application-key]
  (jdbc/with-db-transaction [connection {:datasource (db/get-datasource :db)}]
    (add-new-secret-to-application-in-tx connection application-key)))

(defn add-new-secret-to-application-by-old-secret
  [old-secret]
  (jdbc/with-db-transaction [conn {:datasource (db/get-datasource :db)}]
    (let [connection      {:connection conn}
          application-key (-> (queries/yesql-get-application-key-for-any-version-of-secret {:secret old-secret} connection)
                              (first)
                              :application_key)
          application     (-> (queries/yesql-get-latest-application-by-key
                               {:application_key application-key}
                               connection)
                              (first)
                              (unwrap-application))]
      (add-new-secret-to-application-in-tx conn application-key)
      (:id application))))

(defn application-event-exists?
  [application-key review-key event-types]
  (->> (exec-db :db queries/yesql-application-event-exists {:application_key application-key
                                                           :review_key      review-key
                                                           :event_types     event-types})
       first
       :exists))

(defn get-application-events [application-key]
  (->> (exec-db :db queries/yesql-get-application-events {:application_key application-key})
       (mapv ->kebab-case-kw)
       (mapv #(if (nil? (:virkailija-organizations %))
                (dissoc % :virkailija-organizations)
                %))))

(defn- auditlog-review-note
  [note session audit-logger operation]
  (audit-log/log audit-logger
                 (cond-> {:id        {:applicationOid (:application-key note)
                                      :hakukohdeOid   (:hakukohde note)
                                      :requirement    (:state-name note)
                                      ;; Target-kentät ovat merkkijonoja, id on numero
                                      :noteId         (some-> (:id note) str)}
                          :session   session
                          :operation operation}
                   (= operation audit-log/operation-new)    (assoc :new note)
                   (= operation audit-log/operation-delete) (assoc :old note))))

(defn- edit-application-right-organizations->json [session]
  (->> (-> session :identity :user-right-organizations :edit-applications)
       (map :oid)
       (json/generate-string)))

(defn save-application-review [review session audit-logger]
  (jdbc/with-db-transaction [conn {:datasource (db/get-datasource :db)}]
    (let [connection      {:connection conn}
          app-key         (:application-key review)
          old-review      (when-let [data (first (queries/yesql-get-application-review {:application_key app-key} connection))]
                            {:application_key (:application_key data)
                             :state           (:state data)
                             :score           (some-> (:score data) (.doubleValue))})
          review-to-store {:application_key (:application-key review)
                           :state           (:state review)
                           :score           (:score review)}]
      (when (not= old-review review-to-store)
        (queries/yesql-save-application-review! review-to-store connection)
        (auditlog-review-modify review-to-store old-review session audit-logger))
      (when (not= (:state old-review) (:state review-to-store))
        (let [event {:application_key          app-key
                     :event_type               "review-state-change"
                     :new_review_state         (:state review-to-store)
                     :virkailija_oid           (-> session :identity :oid)
                     :virkailija_organizations (edit-application-right-organizations->json session)
                     :hakukohde                nil
                     :review_key               nil}]
          (:id (queries/yesql-add-application-event<! event connection)))))))

(defn save-application-hakukohde-review-in-tx
  [conn application-key hakukohde-oid hakukohde-review-requirement hakukohde-review-state modified-time session
   audit-logger]
  (let [connection                  {:connection conn}
        review-to-store             {:application_key application-key
                                     :requirement     hakukohde-review-requirement
                                     :state           hakukohde-review-state
                                     :hakukohde       hakukohde-oid
                                     :modified_time   modified-time}
        existing-duplicate-review   (queries/yesql-get-existing-application-hakukohde-review review-to-store connection)
        existing-requirement-review (queries/yesql-get-existing-requirement-review review-to-store connection)]
    (when (empty? existing-duplicate-review)
      (auditlog-review-modify review-to-store (first existing-requirement-review) session audit-logger)
      (queries/yesql-upsert-application-hakukohde-review! review-to-store connection)
      (let [event {:application_key          application-key
                   :event_type               "hakukohde-review-state-change"
                   :new_review_state         (:state review-to-store)
                   :review_key               hakukohde-review-requirement
                   :hakukohde                (:hakukohde review-to-store)
                   :virkailija_oid           (-> session :identity :oid)
                   :virkailija_organizations (edit-application-right-organizations->json session)}]
        (queries/yesql-add-application-event<! event connection)))))

(defn save-application-hakukohde-review
  ([application-key hakukohde-oid hakukohde-review-requirement hakukohde-review-state session audit-logger]
   (save-application-hakukohde-review application-key hakukohde-oid hakukohde-review-requirement hakukohde-review-state
                                      (time/now) session audit-logger))
  ([application-key hakukohde-oid hakukohde-review-requirement hakukohde-review-state modified-time session audit-logger]
   (jdbc/with-db-transaction [conn {:datasource (db/get-datasource :db)}]
     (save-application-hakukohde-review-in-tx conn application-key hakukohde-oid hakukohde-review-requirement
                                              hakukohde-review-state modified-time session audit-logger))))

(defn save-payment-obligation-automatically-changed
  "Only used by automatic tuition fee obligation logic. Sets new obligation state if previous one was not set by
   virkailija and the state transition is allowed. If successful, adds an event marking the obligation was set automatically."
  [application-key hakukohde-oid hakukohde-review-requirement hakukohde-review-state]
  (jdbc/with-db-transaction [conn {:datasource (db/get-datasource :db)}]
    (let [connection                  {:connection conn}
          review-to-store             {:application_key application-key
                                       :requirement     hakukohde-review-requirement
                                       :state           hakukohde-review-state
                                       :hakukohde       hakukohde-oid
                                       :modified_time   (time/now)}
          automatically-changed?      (->> (queries/yesql-get-application-events {:application_key application-key} connection)
                                           (filter #(and (= hakukohde-oid (:hakukohde %))
                                                         (= hakukohde-review-requirement (:review_key %))))
                                           last
                                           :event_type
                                           (= "payment-obligation-automatically-changed"))
          existing-requirement-review (first (queries/yesql-get-existing-requirement-review review-to-store connection))]
      ; Main idea:
      ; - When the state is still unreviewed, it can be always automatically changed.
      ; - When virkailija has made the latest modification to tuition fee obligation (not automatically-changed?)
      ;   we should never override that state automatically anymore.
      ; - Once the state is automatically set as obligated, don't modify further without virkailija input.
      (when (or (and (= "not-obligated" (:state review-to-store))
                     (= "unreviewed" (:state existing-requirement-review "unreviewed")))
                (and (= "unreviewed" (:state review-to-store))
                     (= "not-obligated" (:state existing-requirement-review))
                     automatically-changed?)
                (and (= "obligated" (:state review-to-store))
                     (= "unreviewed" (:state existing-requirement-review "unreviewed")))
                (and (= "obligated" (:state review-to-store))
                     (= "not-obligated" (:state existing-requirement-review))
                     automatically-changed?))
        ; Whenever we set the obligation automatically, also add an event for auditing and possible further state changes.
        (queries/yesql-upsert-application-hakukohde-review! review-to-store connection)
        (let [event {:application_key          application-key
                     :event_type               "payment-obligation-automatically-changed"
                     :new_review_state         (:state review-to-store)
                     :review_key               hakukohde-review-requirement
                     :hakukohde                (:hakukohde review-to-store)
                     :virkailija_oid           nil
                     :virkailija_organizations nil}]
          (queries/yesql-add-application-event<! event connection))))))

(defn save-attachment-hakukohde-review
  [application-key hakukohde-oid attachment-key hakukohde-review-state session audit-logger]
  (jdbc/with-db-transaction [conn {:datasource (db/get-datasource :db)}]
    (let [connection      {:connection conn}
          review-to-store {:application_key application-key
                           :attachment_key  attachment-key
                           :state           hakukohde-review-state
                           :modified_time   (time/now)
                           :hakukohde       hakukohde-oid}]
      (if-let [existing-attachment-review (first (queries/yesql-get-existing-attachment-review review-to-store connection))]
        (when-not (= hakukohde-review-state (:state existing-attachment-review))
          (auditlog-review-modify review-to-store existing-attachment-review session audit-logger)
          (queries/yesql-update-attachment-hakukohde-review! review-to-store connection)
          (let [event {:application_key          application-key
                       :event_type               "attachment-review-state-change"
                       :new_review_state         (:state review-to-store)
                       :review_key               attachment-key
                       :hakukohde                (:hakukohde review-to-store)
                       :virkailija_oid           (-> session :identity :oid)
                       :virkailija_organizations (edit-application-right-organizations->json session)}]
            (queries/yesql-add-application-event<! event connection)))
        (throw (new IllegalStateException (str "No existing attahcment review found for " review-to-store)))))))

(defn save-inherited-attachment-review-in-tx
  "Tallentaa hakijan toiselta hakemukselta perityn liitemerkinnän. Kutsuja kirjaa periytymisen yhtenä hakemuksen
   tapahtumana."
  [conn application-key hakukohde-oid attachment-key hakukohde-review-state modified-time session audit-logger]
  (let [connection      {:connection conn}
        review-to-store {:application_key application-key
                         :attachment_key  attachment-key
                         :state           hakukohde-review-state
                         :modified_time   modified-time
                         :hakukohde       hakukohde-oid}
        existing-review (first (queries/yesql-get-existing-attachment-review review-to-store connection))]
    (when-not (= hakukohde-review-state (:state existing-review))
      (auditlog-review-modify review-to-store existing-review session audit-logger)
      (queries/yesql-update-attachment-hakukohde-review! review-to-store connection))))

(defn save-inherited-application-hakukohde-review-in-tx
  "Tallentaa hakijan toiselta hakemukselta perityn hakukohteen merkinnän. Jos merkintä on jo samassa tilassa, sen
   muokkausaika päivitetään, jotta se ei ole vanhempi kuin periytymisen kattamat liitteet."
  [conn application-key hakukohde-oid hakukohde-review-requirement hakukohde-review-state modified-time session
   audit-logger]
  (let [review-to-store {:application_key application-key
                         :requirement     hakukohde-review-requirement
                         :state           hakukohde-review-state
                         :hakukohde       hakukohde-oid
                         :modified_time   modified-time}]
    (if (seq (queries/yesql-get-existing-application-hakukohde-review review-to-store {:connection conn}))
      (queries/yesql-upsert-application-hakukohde-review! review-to-store {:connection conn})
      (save-application-hakukohde-review-in-tx conn application-key hakukohde-oid hakukohde-review-requirement
                                               hakukohde-review-state modified-time session audit-logger))))

(defn get-applications-by-keys
  [application-keys]
  (mapv unwrap-application
        (exec-db :db queries/yesql-get-applications-by-keys {:application_keys application-keys})))

(defn add-person-oid
  "Add person OID to an application"
  [application-id person-oid]
  (exec-db :db queries/yesql-add-person-oid!
           {:id application-id :person_oid person-oid}))

(defn get-haut
  []
  (mapv ->kebab-case-kw (exec-db :db queries/yesql-get-haut-and-hakukohteet-from-applications {})))

(defn get-direct-form-haut
  []
  (mapv ->kebab-case-kw (exec-db :db queries/yesql-get-direct-form-haut {})))

(defn add-application-feedback
  [feedback]
  (->kebab-case-kw
   (exec-db :db queries/yesql-add-application-feedback<! (transform-keys ->snake_case feedback))))

(defn get-application-feedback-by-form-key
  [form-key]
  (mapv ->kebab-case-kw
        (exec-db :db queries/yesql-get-application-feedback-by-form-key {:form_key form-key})))

(defn- kk-base-educations-old-module [answers]
  (->> [["kk" :higher-education-qualification-in-finland-year-and-date]
        ["avoin" :studies-required-by-higher-education-field]
        ["ulk" :higher-education-qualification-outside-finland-year-and-date]
        ["muu" :other-eligibility-year-of-completion]]
       (remove (fn [[_ id]]
                 (or (not (sequential? (-> answers id :value)))
                     (not (sequential? (-> answers id :value first)))
                     (clojure.string/blank? (-> answers id :value first first)))))
       (map first)))

(defn- kk-base-educations-old-module-pohjakoulutuskklomake [answers]
  (->> [["pohjakoulutus_kk" :higher-education-qualification-in-finland-year-and-date]
        ["pohjakoulutus_avoin" :studies-required-by-higher-education-field]
        ["pohjakoulutus_ulk" :higher-education-qualification-outside-finland-year-and-date]
        ["pohjakoulutus_muu" :other-eligibility-year-of-completion]]
       (remove (fn [[_ id]]
                 (or (not (sequential? (-> answers id :value)))
                     (not (sequential? (-> answers id :value first)))
                     (clojure.string/blank? (-> answers id :value first first)))))
       (map first)))

(defn- kk-base-educations-pohjakoulutuskklomake [answers]
  (distinct (concat (-> answers :higher-completed-base-education :value)
                    (kk-base-educations-old-module-pohjakoulutuskklomake answers))))

(defn- kk-base-educations-new-module [answers]
  (let [m {"pohjakoulutus_yo"              ["yo"]
           "pohjakoulutus_yo_ammatillinen" ["yo" "am"]
           "pohjakoulutus_am"              ["am"]
           "pohjakoulutus_amp"             ["am"]
           "pohjakoulutus_amv"             ["am"]
           "pohjakoulutus_amt"             ["amt"]
           "pohjakoulutus_kk"              ["kk"]
           "pohjakoulutus_avoin"           ["avoin"]
           "pohjakoulutus_ulk"             ["ulk"]
           "pohjakoulutus_muu"             ["muu"]}]
    (->> (-> answers :higher-completed-base-education :value)
         (mapcat m)
         distinct)))

(defn- kk-base-educations [answers]
  (distinct (concat (kk-base-educations-old-module answers)
                    (kk-base-educations-new-module answers))))

(defn- korkeakoulututkinto-vuosi [answers]
  (cond (or (= "Yes" (get-in answers [:finnish-vocational-before-1995 :value] "No"))
            ;; kevään 2019 kk yhteishaun lomakkeella vastauksien tunnisteina "0" ja "1"
            (= "0" (get-in answers [:finnish-vocational-before-1995 :value] "1")))
        (Integer/valueOf (get-in answers [:finnish-vocational-before-1995--year-of-completion :value]))
        ;; syksyn 2018 kk yhteishaun lomakkeella kysymyksellä on satunnainen tunniste
        (= "0" (get-in answers [:2bfb9ea5-3896-4d82-9966-a03d418012fb :value]))
        (Integer/valueOf (get-in answers [:ea33f9b9-674c-4513-9b0c-93c22a24043e :value]))
        :else
        nil))

(def ^:private date-time-formatter
  (-> (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss")
      (.withZone (time/time-zone-for-id "Europe/Helsinki"))))

(def ^:private zoned-date-time-formatter
  (-> (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss.SSSXXX")
      (.withZone (time/time-zone-for-id "Europe/Helsinki"))))

(def ^:private utc-date-time-formatter
  (-> (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss'Z'")
      (.withZone (time/time-zone-for-id "UTC"))))

(defn- unwrap-hakurekisteri-application
  [{:keys [key haku hakukohde created_time submitted person_oid lang email content
           payment-obligations eligibilities attachment_reviews]}]
  (let [answers  (answers-by-key (:answers content))
        foreign? (not= finland-country-code (-> answers :country-of-residence :value))]
    {:oid                         key
     :personOid                   person_oid
     :createdTime                 (.format date-time-formatter created_time) ; viimeisimmän hakemusversion luontihetki
     :hakemusFirstSubmittedTime  (.format date-time-formatter submitted) ; ensimmäisen hakemusversion luontihetki
     :applicationSystemId         haku
     :kieli                       lang
     :hakukohteet                 hakukohde
     :email                       email
     :matkapuhelin                (-> answers :phone :value)
     :lahiosoite                  (-> answers :address :value)
     :postinumero                 (-> answers :postal-code :value)
     :postitoimipaikka            (if foreign?
                                    (-> answers :city :value)
                                    (-> answers :postal-office :value))
     ;; Default asuinmaa to finland for forms that are from before
     ;; country-of-residence was implemented, or copied from those forms.
     :asuinmaa                    (or (-> answers :country-of-residence :value) "246")
     :kotikunta                   (-> answers :home-town :value)
     ; Newer Sure APIs use the unmapped kkPohjakoulutusLomake codes.
     ; Older ones still require mapped ones for compatibility.
     :kkPohjakoulutus             (kk-base-educations answers)
     :kkPohjakoulutusLomake       (kk-base-educations-pohjakoulutuskklomake answers)
     :sahkoisenAsioinninLupa      (= "Kyllä" (-> answers :sahkoisen-asioinnin-lupa :value))
     :valintatuloksenJulkaisulupa (= "Kyllä" (-> answers :valintatuloksen-julkaisulupa :value))
     :koulutusmarkkinointilupa    (= "Kyllä" (-> answers :koulutusmarkkinointilupa :value))
     :korkeakoulututkintoVuosi    (korkeakoulututkinto-vuosi answers)
     :paymentObligations          (reduce-kv #(assoc %1 (name %2) %3) {} payment-obligations)
     :attachments                 (reduce-kv #(assoc %1 (name %2) %3) {} attachment_reviews)
     :eligibilities               (reduce-kv #(assoc %1 (name %2) %3) {} eligibilities)}))

(defn- unwrap-hakurekisteri-person-info
  [{:keys [key person_oid ssn]}]
  {:oid       key
   :personOid person_oid
   :ssn       ssn})

(defn- unwrap-hakurekisteri-application-toinenaste
  [questions urheilija-amm-hakukohdes haun-hakukohteet
   {:keys [key hakukohde created_time submitted person_oid lang email content attachment_reviews]}]
  (let [answers           (answers-by-key (:answers content))
        urheilija-amm-set (set urheilija-amm-hakukohdes)
        shared            (toinenaste-util/build-toinenaste-payload
                            {:answers                  answers
                             :hakukohde-oids           hakukohde
                             :lang                     lang
                             :person-oid               person_oid
                             :questions                questions
                             :get-hakukohde-fn         (fn [oid] (first (filter #(= oid (:oid %)) haun-hakukohteet)))
                             :urheilija-amm-hakukohde? #(contains? urheilija-amm-set %)})]
    (assoc shared
           :oid                       key
           :createdTime               (.format date-time-formatter created_time) ;viimeisimmän hakemusversion luontihetki
           :hakemusFirstSubmittedTime (.format date-time-formatter submitted) ;ensimmäisen hakemusversion luontihetki
           :email                     email
           :attachments               (reduce-kv #(assoc %1 (name %2) %3) {} attachment_reviews))))

(defn suoritusrekisteri-applications
  [haku-oid hakukohde-oids person-oids modified-after offset]
  (let [as (->> (jdbc/with-db-connection [connection {:datasource (db/get-datasource :db)}]
                  (queries/yesql-suoritusrekisteri-applications
                   {:haku_oid       haku-oid
                    :hakukohde_oids (some->> (seq hakukohde-oids)
                                             to-array
                                             (.createArrayOf (:connection connection) "varchar"))
                    :person_oids    (some->> (seq person-oids)
                                             to-array
                                             (.createArrayOf (:connection connection) "text"))
                    :modified_after (some-> modified-after
                                            (LocalDateTime/parse (DateTimeFormatter/ofPattern "yyyyMMddHHmm"))
                                            (.atZone (time/time-zone-for-id "Europe/Helsinki"))
                                            .toOffsetDateTime)
                    :offset         offset}
                   {:connection connection}))
                (map unwrap-hakurekisteri-application))]
    (merge {:applications as}
           (when-let [a (first (drop 999 as))]
             {:offset (:oid a)}))))

(defn suoritusrekisteri-person-info
  [haku-oid hakukohde-oids offset]
  (let [as (->> (jdbc/with-db-connection [connection {:datasource (db/get-datasource :db)}]
                                         (queries/yesql-suoritusrekisteri-person-info
                                           {:haku_oid       haku-oid
                                            :hakukohde_oids (some->> (seq hakukohde-oids)
                                                                     to-array
                                                                     (.createArrayOf (:connection connection) "varchar"))
                                            :offset         offset}
                                           {:connection connection}))
                (map unwrap-hakurekisteri-person-info))]
    (merge {:applications as}
           (when-let [a (first (drop 199999 as))];todo, set a reasonable limit, in case 200000 is problematic somehow.
             {:offset (:oid a)}))))

(defn suoritusrekisteri-applications-toinenaste
  [haku-oid hakukohde-oids person-oids modified-after offset questions urheilija-amm-hakukohdes haun-hakukohteet]
   (let [as (->> (jdbc/with-db-connection [connection {:datasource (db/get-datasource :db)}]
                                          (queries/yesql-suoritusrekisteri-applications
                                            {:haku_oid       haku-oid
                                             :hakukohde_oids (some->> (seq hakukohde-oids)
                                                                      to-array
                                                                      (.createArrayOf (:connection connection) "varchar"))
                                             :person_oids    (some->> (seq person-oids)
                                                                      to-array
                                                                      (.createArrayOf (:connection connection) "text"))
                                             :modified_after (some-> modified-after
                                                                     (LocalDateTime/parse (DateTimeFormatter/ofPattern "yyyyMMddHHmm"))
                                                                     (.atZone (time/time-zone-for-id "Europe/Helsinki"))
                                                                     .toOffsetDateTime)
                                             :offset         offset}
                                            {:connection connection}))
                 (map #(unwrap-hakurekisteri-application-toinenaste questions urheilija-amm-hakukohdes haun-hakukohteet %)))]
     (merge {:applications as}
            (when-let [a (first (drop 999 as))]
              {:offset (:oid a)}))))

(defn- requirement-names-mapped-to-states
  [requirements]
  (reduce (fn [acc requirement]
            (assoc acc (-> requirement :requirement keyword ->camelCase) (:state requirement)))
          {}
          requirements))

(defn- requirement-names-mapped-to-states-by-hakukohde
  [requirements-by-hakukohde]
  (reduce (fn [acc [hakukohde-oid requirements]]
            (assoc acc hakukohde-oid (requirement-names-mapped-to-states requirements)))
          {}
          requirements-by-hakukohde))

(defn- hakutoiveet-to-list
  [hakutoiveet]
  (map (fn [[hakukohde-oid requirements]]
         (merge (dissoc requirements :selectionState)
                {:hakukohdeOid hakukohde-oid}))
       hakutoiveet))

(defn- hakutoiveet-priority-order
  [hakukohteet-in-priority-order hakutoiveet]
  (map (fn [hakukohde-oid]
         (->> hakutoiveet
              (filter #(= hakukohde-oid (:hakukohdeOid %)))
              first))
       hakukohteet-in-priority-order))

(defn- unwrap-external-application-hakutoiveet
  [application]
  (->> (application-states/get-all-reviews-for-all-requirements
        (clojure.set/rename-keys
         application
         {:application_hakukohde_reviews :application-hakukohde-reviews}))
       (group-by :hakukohde)
       requirement-names-mapped-to-states-by-hakukohde
       hakutoiveet-to-list
       (hakutoiveet-priority-order (:hakukohde application))))

(defn- unwrap-external-application
  [{:keys [key haku organization_oid person_oid lang email content] :as application}]
  (let [answers (answers-by-key (:answers content))]
    {:oid              key
     :hakuOid          haku
     :organization-oid organization_oid
     :henkiloOid       person_oid
     :asiointikieli    lang
     :email            email
     :lahiosoite       (-> answers :address :value)
     :postinumero      (-> answers :postal-code :value)
     :postitoimipaikka (or (-> answers :postal-office :value)
                           (-> answers :city :value))
     :maa              (-> answers :country-of-residence :value)
     :hakutoiveet      (unwrap-external-application-hakutoiveet application)}))

(defn get-external-applications ;; deprecated, use valinta-tulos-service-applications
  [haku-oid hakukohde-oid hakemus-oids]
  (->> (exec-db :db
                queries/yesql-applications-by-haku-and-hakukohde-oids
                {:haku_oid       haku-oid
                 ;; Empty string to avoid empty parameter lists
                 :hakukohde_oids (cond-> [""]
                                         (some? hakukohde-oid)
                                         (conj hakukohde-oid))
                 :hakemus_oids   (cons "" hakemus-oids)})
       (map unwrap-external-application)))

(defn valinta-tulos-service-applications
  [haku-oid hakukohde-oid hakemus-oids offset include-yhteystiedot?]
  (let [as (jdbc/with-db-transaction [connection {:datasource (db/get-datasource :db)}]
             (map #(cond-> (hash-map :oid (:oid %)
                                     :hakuOid (:haku %)
                                     :hakukohdeOids (:hakukohde %)
                                     :henkiloOid (:person-oid %)
                                     :asiointikieli (:asiointikieli %)
                                     :email (:email %)
                                     :jattoAjanhetki (some->> (:submitted %) (.format utc-date-time-formatter))
                                     :paymentObligations (zipmap (vec (map (fn [x] (key x)) (:payment-obligations %)))
                                                                 (vec (map (fn [x] (case (val x)
                                                                                     "unreviewed" "NOT_CHECKED"
                                                                                     "obligated" "REQUIRED"
                                                                                     "not-obligated" "NOT_REQUIRED"))
                                                                           (:payment-obligations %)))))
                     include-yhteystiedot?
                     (assoc :lahiosoite       (:lahiosoite %)
                            :postinumero      (:postinumero %)
                            :postitoimipaikka (:postitoimipaikka %)
                            :puhelinnumero    (:puhelinnumero %)))
                  (queries/yesql-valinta-tulos-service-applications
                    {:haku_oid             haku-oid
                     :hakukohde_oid        hakukohde-oid
                     :hakemus_oids         (some->> (seq hakemus-oids)
                                                   to-array
                                                   (.createArrayOf (:connection connection) "text"))
                     :offset               offset
                     :include_yhteystiedot (boolean include-yhteystiedot?)}
                    {:connection connection})))]
    (merge {:applications as}
           (when-let [a (first (drop 4999 as))]
             {:offset (:oid a)}))))

(defn- convert-asiointikieli [kielikoodi]
  (cond
    (= "fi" kielikoodi) {:kieliKoodi "fi" :kieliTyyppi "suomi"}
    (= "sv" kielikoodi) {:kieliKoodi "sv" :kieliTyyppi "svenska"}
    (= "en" kielikoodi) {:kieliKoodi "en" :kieliTyyppi "english"}
    :else               {:kieliKoodi "" :kieliTyyppi ""}))

(defn valinta-ui-applications
  [query person-service]
  (jdbc/with-db-connection [connection {:datasource (db/get-datasource :db)}]
    (->> {:connection connection}
         (queries/yesql-valinta-ui-applications (-> (merge {:application_oids nil
                                                            :name             nil
                                                            :haku             nil
                                                            :hakukohde        nil
                                                            :ssn              nil
                                                            :person_oid       nil}
                                                           (transform-keys ->snake_case query))
                                                    (update :application_oids
                                                            #(some->> (seq %)
                                                                      to-array
                                                                      (.createArrayOf (:connection connection) "text")))
                                                    (update :hakukohde
                                                            #(some->> (seq %)
                                                                      to-array
                                                                      (.createArrayOf (:connection connection) "varchar")))))
         (map #(assoc (->kebab-case-kw %)
                      :hakutoiveet
                      (unwrap-external-application-hakutoiveet %)))
         (map #(select-keys % [:oid
                               :haku-oid
                               :person-oid
                               :asiointikieli
                               :lahiosoite
                               :postinumero
                               :hakukohde
                               :hakutoiveet
                               :answers]))
         (application-util/enrich-persons-from-onr person-service)
         (map #(dissoc % :answers))
         (map #(assoc % :asiointikieli (convert-asiointikieli (get % :asiointikieli)))))))

(defn- unwrap-person-and-hakemus-oid
  [{:keys [key person_oid]}]
  {key person_oid})

(defn get-person-and-application-oids
  ([haku-oid hakukohde-oids]
  (->> (exec-db :db queries/yesql-applications-by-haku-and-hakukohde-oids {:haku_oid       haku-oid
                                                                           ;; Empty string to avoid empty parameter lists
                                                                           :hakukohde_oids (cons "" hakukohde-oids)
                                                                           :hakemus_oids   [""]})
       (map unwrap-person-and-hakemus-oid)
       (into {})))
  ([haku-oid]
  (get-person-and-application-oids haku-oid nil)))

(defn- create-processing-state-change-audit-log-entry
  [session application-key hakukohde-oids to-state]
  {:new       {:application_key          application-key
               :event_type               "hakukohde-review-state-change"
               :new_review_state         to-state
               :virkailija_oid           (-> session :identity :oid)
               :virkailija_organizations (edit-application-right-organizations->json session)
               :first_name               (:first-name session)
               :last_name                (:last-name session)
               :review_key               "processing-state"}
   :id        {:applicationOid application-key
               :hakukohdeOids (clojure.string/join ", " (set hakukohde-oids))
               :requirement    "processing-state"}
   :operation audit-log/operation-modify
   :session   session})

(defn applications-authorization-data [application-keys]
  (map ->kebab-case-kw
       (exec-db :db queries/yesql-applications-authorization-data
                {:application_keys application-keys})))

(def ^:private nonexistent-application-keys-chunk-size 10000)

(defn nonexistent-application-keys
  "Hakee hakemukset erissä, koska jokainen avain on kyselyssä oma parametrinsa
   ja PostgreSQL-ajuri sallii enintään 65535 parametria per kysely."
  [application-keys]
  (let [distinct-keys (distinct application-keys)
        existing-keys (->> distinct-keys
                           (partition-all nonexistent-application-keys-chunk-size)
                           (mapcat applications-authorization-data)
                           (map :key)
                           set)]
    (vec (remove existing-keys distinct-keys))))

(defn persons-applications-authorization-data [person-oids]
  (map ->kebab-case-kw
       (exec-db :db queries/yesql-persons-applications-authorization-data
                {:person_oids person-oids})))

(defn mass-update-application-states
  [session application-keys hakukohde-oids from-state to-state audit-logger]
  (log/info "Mass updating" (count application-keys) "applications from" from-state "to" to-state "with hakukohtees" hakukohde-oids)
  (let [{:keys [audit-log-entries updated-count]}
        (jdbc/with-db-transaction [connection {:datasource (db/get-datasource :db)}]
          (let [modified-time  (time/now)
                reviews-to-update (queries/yesql-get-bulk-processing-state-reviews
                                    {:application_keys application-keys
                                     :hakukohde_oids   hakukohde-oids
                                     :from_state       from-state}
                                    {:connection connection})
                missing-unprocessed-reviews (if (= "unprocessed" from-state)
                                             (queries/yesql-get-missing-processing-state-reviews-for-latest-applications
                                               {:application_keys application-keys
                                                :hakukohde_oids   hakukohde-oids}
                                               {:connection connection})
                                             [])
                changed-reviews (into (vec reviews-to-update) missing-unprocessed-reviews)
                grouped-updates (group-by :application_key changed-reviews)
                application-event-base {:event_type               "hakukohde-review-state-change"
                                        :new_review_state         to-state
                                        :virkailija_oid           (-> session :identity :oid)
                                        :virkailija_organizations (edit-application-right-organizations->json session)
                                        :review_key               "processing-state"}]
            (when (seq reviews-to-update)
              (queries/yesql-bulk-update-processing-state-reviews!
                {:application_keys application-keys
                 :hakukohde_oids   hakukohde-oids
                 :from_state       from-state
                 :to_state         to-state
                 :modified_time    modified-time}
                {:connection connection})
              )
            (when (seq missing-unprocessed-reviews)
              (queries/yesql-create-missing-processing-state-reviews!
                {:application_keys application-keys
                 :hakukohde_oids   hakukohde-oids
                 :to_state         to-state
                 :modified_time    modified-time}
                {:connection connection}))
            (doseq [{:keys [application_key hakukohde]} changed-reviews]
                (queries/yesql-add-application-event<! (assoc application-event-base
                                                              :application_key application_key
                                                              :hakukohde hakukohde)
                                                       {:connection connection}))
            {:audit-log-entries (mapv (fn [[application-key reviews]]
                                        (create-processing-state-change-audit-log-entry
                                          session
                                          application-key
                                          (map :hakukohde reviews)
                                          to-state))
                                      grouped-updates)
             :updated-count     (count changed-reviews)}))]
    (doseq [audit-log-entry audit-log-entries]
      (audit-log/log audit-logger audit-log-entry))
    updated-count))

(defn add-application-event-in-tx [conn event session]
  (-> {:event_type               nil
       :new_review_state         nil
       :virkailija_oid           (-> session :identity :oid)
       :virkailija_organizations (some-> session edit-application-right-organizations->json)
       :hakukohde                nil
       :review_key               nil}
      (merge (transform-keys ->snake_case event))
      (queries/yesql-add-application-event<! {:connection conn})
      (dissoc :virkailija_oid)
      (merge (select-keys (:identity session) [:first-name :last-name]))
      (->kebab-case-kw)))

(defn add-application-event [event session]
  (jdbc/with-db-transaction [db {:datasource (db/get-datasource :db)}]
                            (add-application-event-in-tx db event session)))


(defn add-review-note [note session audit-logger]
  {:pre [(-> note :application-key clojure.string/blank? not)
         (-> note :notes clojure.string/blank? not)]}
  (let [stored (-> (exec-db :db queries/yesql-add-review-note<! {:application_key          (:application-key note)
                                                                 :notes                    (:notes note)
                                                                 :virkailija_oid           (-> session :identity :oid)
                                                                 :hakukohde                (:hakukohde note)
                                                                 :virkailija_organizations (edit-application-right-organizations->json session)
                                                                 :state_name               (:state-name note)})
                   util/remove-nil-values
                   (merge (select-keys (:identity session) [:first-name :last-name]))
                   (dissoc :virkailija_oid :removed)
                   (->kebab-case-kw))]
    (auditlog-review-note stored session audit-logger audit-log/operation-new)
    stored))

(defn get-review-note-by-id [note-id]
  (some-> (exec-db :db queries/yesql-get-review-note-by-id {:id note-id})
          first
          (->kebab-case-kw)))

(defn get-application-info-for-valintapiste [haku-oid hakukohde-oid]
  (->> (exec-db :db queries/yesql-valintapiste-applications {:haku_oid haku-oid :hakukohde_oid hakukohde-oid})
       (map (fn [{:keys [haku-oid hakemus-oid henkilo-oid hakukohde-oids hakemus-tila]}]
              {:hakemus_oid    hakemus-oid
               :hakemus_tila   hakemus-tila
               :haku_oid       haku-oid
               :henkilo_oid    henkilo-oid
               :hakukohde_oids hakukohde-oids}))))

(defn- get-application-eligibilities-by-hakutoive [application]
  (let [eligibilities-by-hakukohde (:application_hakukohde_reviews application)]
    (->> (:hakutoiveet application)
         (map-indexed
          (fn [index hakukohde-oid]
            (let [preference             (format "preference%d-Koulutus-id" (inc index))
                  preference-eligibility (str preference "-eligibility")
                  eligibility            (get eligibilities-by-hakukohde (keyword hakukohde-oid) "unreviewed")]
              {preference             hakukohde-oid
               preference-eligibility eligibility})))
         (into {}))))

(defn- indexed-by-question-group [index-fn key values]
  (apply concat (keep-indexed (fn [i values]
                                (when (some? values)
                                  (index-fn (format "%s_group%d" key i) values)))
                              values)))

(defn- indexed-by-values [key values]
  (map (fn [value]
         [(format "%s_%s" key value) value])
       values))

(defn- indexed-by-value-order [key values]
  (map-indexed (fn [i value]
                 [(format "%s_%d" key i) value])
               values))

(defn- not-indexed [key values]
  [[key (if (nil? (first values))
          ""
          (first values))]])

(defn flatten-application-answers [answers]
  (reduce
   (fn [acc {:keys [key value fieldType] :as answer}]
     (let [index-fn (cond (= "multipleChoice" fieldType)
                          indexed-by-values
                          (or (= "textField" fieldType)
                              (= "attachment" fieldType))
                          indexed-by-value-order
                          :else
                          not-indexed)]
       (into acc (cond (util/is-question-group-answer? value)
                       (indexed-by-question-group index-fn key value)
                       (vector? value)
                       (index-fn key value)
                       (string? value)
                       [[key value]]
                       (nil? value)
                       [[key ""]]
                       :else
                       (throw (new RuntimeException
                                   (str "Unknown answer form " answer)))))))
   {}
   answers))

(defn- unwrap-valintalaskenta-application [application]
  (let [keyword-values             (flatten-application-answers (->> application
                                                                     :content
                                                                     :answers
                                                                     (filter #(not= "hakukohteet" (:key %)))))
        eligibilities-by-hakutoive (get-application-eligibilities-by-hakutoive application)
        kk-tutkintovuosi (korkeakoulututkinto-vuosi (answers-by-key (get-in application [:content :answers])))]
    (-> application
        (dissoc :content :application_hakukohde_reviews)
        (assoc :maksuvelvollisuus (reduce-kv #(assoc %1 (name %2) %3) {} (:maksuvelvollisuus application)))
        (assoc :keyValues (merge keyword-values eligibilities-by-hakutoive))
        (assoc :hakutoiveet (unwrap-external-application-hakutoiveet application))
        (dissoc :hakukohde)
        (assoc :korkeakoulututkintoVuosi kk-tutkintovuosi)
        (clojure.set/rename-keys {:key :hakemusOid :person_oid :personOid :haku :hakuOid}))))

(defn get-applications-for-valintalaskenta [hakukohde-oid application-keys]
  (let [partition-size 10000
        fetch          (fn [key-partition]
                         (->> (exec-db :db queries/yesql-valintalaskenta-applications
                                       {:hakukohde_oid    hakukohde-oid
                                        :application_keys (cons "" key-partition)})
                              (map unwrap-valintalaskenta-application)))]
    (if (empty? application-keys)
      (fetch [])
      (->> application-keys
           (partition partition-size partition-size nil)
           (mapcat fetch)))))

(defn get-application-oids-for-valintalaskenta [hakukohde-oids]
  (set (->> (exec-db :db queries/yesql-valintalaskenta-application-oids
                     {:hakukohde_oids hakukohde-oids})
            (map :key))))

(defn get-raw-key-values [answers]
  (reduce
    (fn [acc {:keys [key value]}]
      (into acc [[key value]]))
    {}
    answers))

(defn- unwrap-siirtotiedosto-application [application]
  (let [attachments (->> application
                         :content
                         :answers
                         (filter #(="attachment" (:fieldType %)))
                         flatten-application-answers)
        keyword-values (->> application
                            :content
                            :answers
                            (filter #(not= "hakukohteet" (:key %)))
                            get-raw-key-values)
        payment-state   (or (:application-payment-states application) {})]
    (-> application
        (assoc :attachments attachments)
        (assoc :keyValues keyword-values)
        (assoc :application-payment-states payment-state)
        (clojure.set/rename-keys {:key :hakemusOid
                                  :person-oid :personOid
                                  :haku :hakuOid
                                  :application-payment-states :applicationPaymentState
                                  :kk-application-payment-permit-check :kkApplicationPaymentPermitCheck}))))

(defn- parse-siirto-time
  [value]
  (cond
    (nil? value) nil
    (instance? java.time.ZonedDateTime value) value
    (string? value) (c/from-string value)
    :else (c/from-long value)))

(defn- assoc-parsed-optional-time
  [m key]
  (let [raw-value (get m key ::missing)]
    (if (= ::missing raw-value)
      m
      (let [parsed-time (parse-siirto-time raw-value)]
        (if (some? parsed-time)
          (assoc m key parsed-time)
          (dissoc m key))))))

(defn- parse-siirto-total
  [value]
  (cond
    (nil? value) nil
    (number? value) value
    :else (edn/read-string value)))

(defn- unwrap-siirto-application [application]
  (let [attachments (->> application
                         :content
                         :answers
                         (filter #(="attachment" (:fieldType %)))
                         flatten-application-answers)
        keyword-values (->> application
                            :content
                            :answers
                            (filter #(not= "hakukohteet" (:key %)))
                            flatten-application-answers)
        application-hakukohde-reviews (map #(assoc-parsed-optional-time % :modified-time)
                                           (or (:application-hakukohde-reviews application) []))
        application-hakukohde-attachment-reviews (or (:application-hakukohde-attachment-reviews application) [])
        application-review-notes (map #(update % :created parse-siirto-time)
                                      (or (:application-review-notes application) []))
        application-payment-states (map (fn [state]
                                          (-> state
                                              (update :total parse-siirto-total)
                                              (update :modified parse-siirto-time)
                                              (update :reminderSentAt parse-siirto-time)))
                                        (or (:application-payment-states application) []))
        kk-application-payment-permit-checks (:kk-application-payment-permit-checks application)
        submitted-formatted (.format zoned-date-time-formatter (:submitted application))
        created-formatted (.format zoned-date-time-formatter (:created application))
        modified-formatted (.format zoned-date-time-formatter (:modified application))]
  (-> application
      (dissoc :content
              :application-hakukohde-reviews
              :application-hakukohde-attachment-reviews
              :application-review-notes
              :application-payment-states
              :kk-application-payment-permit-checks
              :submitted
              :created
              :modified)
      (assoc :attachments attachments)
      (assoc :keyValues keyword-values)
      (assoc :hakukohdeReviews application-hakukohde-reviews)
      (assoc :hakukohdeAttachmentReviews application-hakukohde-attachment-reviews)
      (assoc :applicationReviewNotes application-review-notes)
      (assoc :applicationPaymentStates application-payment-states)
      (assoc :kkApplicationPaymentPermitCheck kk-application-payment-permit-checks)
      (assoc :originallySubmitted submitted-formatted)
      (assoc :versionCreated created-formatted)
      (assoc :versionModified modified-formatted)
      (clojure.set/rename-keys {:key :hakemusOid :person-oid :personOid :haku :hakuOid}))))

(defn siirto-applications [hakukohde-oid haku-oid application-keys modified-after return-inactivated]
  (->> (exec-db :db queries/yesql-siirto-applications {:hakukohde_oid      hakukohde-oid
                                                       :haku_oid           haku-oid
                                                       :application_keys   (cons "" application-keys)
                                                       :modified_after     modified-after
                                                       :return_inactivated (boolean return-inactivated)})
       (map unwrap-siirto-application)))

(defn siirtotiedosto-applications-for-ids [ids]
  (log/info "Fetching applications for" (count ids) "ids.")
  (->> (exec-db :db queries/yesql-get-siirtotiedosto-applications-for-ids {:ids ids})
       (map unwrap-siirtotiedosto-application)))

(defn siirtotiedosto-application-ids [{:keys [window-start window-end haku-oid] :as params}]
  (log/info "Fetching application ids for params:" params)
  (if (some? haku-oid)
    (exec-db :db queries/yesql-get-siirtotiedosto-application-ids-for-haku {:haku_oid haku-oid})
    (exec-db :db queries/yesql-get-siirtotiedosto-application-ids {:window_start window-start
                                                                   :window_end window-end})))
(defn kouta-application-count-for-hakukohde [hakukohde-oid]
  (->> (exec-db :db queries/yesql-kouta-application-count-for-hakukohde {:hakukohde_oid    hakukohde-oid})
       (map #(:application_count %))
       (first)))

(defn remove-review-note
  "Poistaa muistiinpanon loogisesti. Ottaa parametriksi jo haetun muistiinpanon, jonka kutsuja
   on hakenut oikeustarkistusta varten. Palauttaa nil, jos muistiinpano oli jo poistettu kirjoitushetkellä, jolloin
   ylimääräistä auditlokimerkintää ei synny."
  [note session audit-logger]
  (when-not (zero? (exec-db :db queries/yesql-remove-review-note! {:id (:id note)}))
    ;; virkailija-oid jätetään merkintään, sillä se on myös poiston oikeusperuste: oman muistiinpanon
    ;; saa poistaa pelkällä katseluoikeudella
    (auditlog-review-note (dissoc note :removed)
                          session
                          audit-logger
                          audit-log/operation-delete)
    (:id note)))

(defn get-application-keys-for-person-oid [person-oid]
  (exec-db :db queries/yesql-get-latest-application-keys-distinct-by-person-oid {:person_oid person-oid}))

(defn- construct-application-version-changes [all-versions base-comparison-object-fn koodisto-cache]
  (let [all-versions-paired  (map vector all-versions (rest all-versions))
        get-koodisto-options (partial koodisto/get-koodisto-options
                                      koodisto-cache)]
    (map (fn [[older-application newer-application]]
           (let [older-version-answers (util/application-answers-by-key older-application)
                 newer-version-answers (util/application-answers-by-key newer-application)
                 answer-keys           (set (concat (keys older-version-answers) (keys newer-version-answers)))
                 lang                  (or (-> newer-application :lang keyword) :fi)
                 form-fields           (util/form-fields-by-id (forms/get-form-by-application newer-application))]
             (into (base-comparison-object-fn newer-application)
                   (for [key   answer-keys
                         :let  [old-value (-> older-version-answers key :value)
                                new-value (-> newer-version-answers key :value)
                                field     (key form-fields)]
                         :when (not= old-value new-value)]
                     {key {:label (-> field :label lang)
                           :old   (util/populate-answer-koodisto-values old-value field get-koodisto-options)
                           :new   (util/populate-answer-koodisto-values new-value field get-koodisto-options)}}))))
         all-versions-paired)))

(defn get-application-version-changes [koodisto-cache application-key]
  (let [all-versions         (exec-db :db
                                      queries/yesql-get-application-versions
                                      {:application_key application-key})]
    (construct-application-version-changes all-versions (fn [_] {}) koodisto-cache)))

(defn get-application-ids-for-haku
  [haku-oid]
  (map :id (exec-db :db queries/yesql-get-application-ids-for-haku {:haku haku-oid})))

(defn get-application-person-oids-for-haku
  [haku-oid]
  (map :person_oid (exec-db :db queries/yesql-get-application-person-oids-for-haku {:haku haku-oid})))

(defn mass-delete-application-data
  [session application-keys delete-ordered-by reason-of-delete audit-logger]
  (log/info "Mass deleting" (count application-keys) "applications" application-keys)
  (let [not-deleted-keys (conj [] (doall
                                    (map #(if
                                            (or
                                              (> (:count (first (exec-db :db queries/yesql-get-application-events-processed-count-by-application-key {:key %}))) 0)
                                              (= (:state (get-application-review %)) "inactivated"))
                                            (do
                                              (log/info "Deleting application data for application key:" %)
                                              (try
                                                (exec-db :db queries/yesql-add-application-delete-history! {:application_key   %
                                                                                                            :deleted_by        (get-in session [:identity :oid])
                                                                                                            :delete_ordered_by delete-ordered-by
                                                                                                            :reason_of_delete  reason-of-delete})
                                                (exec-db :db queries/yesql-delete-multi-answers-by-application-key! {:key %})
                                                (exec-db :db queries/yesql-delete-multi-answer-values-by-application-key! {:key %})
                                                (exec-db :db queries/yesql-delete-information-requests-by-application-key! {:key %})
                                                (exec-db :db queries/yesql-delete-group-answers-by-application-key! {:key %})
                                                (exec-db :db queries/yesql-delete-group-answer-values-by-application-key! {:key %})
                                                (exec-db :db queries/yesql-delete-group-answer-groups-by-application-key! {:key %})
                                                (exec-db :db queries/yesql-delete-field-deadlines-by-application-key! {:key %})
                                                (exec-db :db queries/yesql-delete-kk-application-payment-permit-checks-by-application-key! {:key %})
                                                (exec-db :db queries/yesql-delete-application-secrets-by-application-key! {:key %})
                                                (exec-db :db queries/yesql-delete-application-review-notes-by-application-key! {:key %})
                                                (exec-db :db queries/yesql-delete-application-reviews-by-application-key! {:key %})
                                                (exec-db :db queries/yesql-delete-application-hakukohde-reviews-by-application-key! {:key %})
                                                (exec-db :db queries/yesql-delete-application-hakukohde-attachment-reviews-by-application-key! {:key %})
                                                (exec-db :db queries/yesql-delete-application-events-by-application-key! {:key %})
                                                (exec-db :db queries/yesql-delete-answers-by-application-key! {:key %})
                                                (exec-db :db queries/yesql-delete-application-by-application-key! {:key %})
                                                (audit-log/log audit-logger
                                                               {:new       {:application-key   %
                                                                            :deleted_by        (get-in session [:identity :oid])
                                                                            :delete_ordered_by delete-ordered-by
                                                                            :reason_of_delete  reason-of-delete}
                                                                :id        {:applicationOid %}
                                                                :session   session
                                                                :operation audit-log/operation-delete})
                                                (catch Exception e (log/error e "Delete failed for application-key:" % ", Exception:" e))))
                                            (do
                                              (log/warn "Application" % "status is not processed or inactivated or application is not found - deletion skipped.")
                                              %))
                                         application-keys)))]
    (remove nil? (vec (flatten not-deleted-keys)))))


(defn- inactivate-application
  [session reason-of-inactivation audit-logger application-key]
  (if (contains? #{"active" "processing" "unprocessed"}
                 (:state (get-application-review application-key)))
    (do
      (log/info "Inactivating application for application key" application-key)
      (try
        (save-application-review {:application-key application-key :state "inactivated"} session audit-logger)
        (add-review-note {:application-key application-key :notes reason-of-inactivation} session audit-logger)
        nil
        (catch Exception e
          (log/error e "Inactivation failed for application key" application-key "exception:" e)
          application-key)))
    (do
      (log/warn "Application" application-key "was not found or active - inactivation skipped.")
      application-key)))

(defn- reactivate-application
  [session reason-of-reactivation audit-logger application-key]
  (if (= (:state (get-application-review application-key)) "inactivated")
    (do
      (log/info "Reactivating application for application key" application-key)
      (try
        (save-application-review {:application-key application-key
                                  :state application-review-states/initial-application-review-state}
                                 session audit-logger)
        (add-review-note {:application-key application-key :notes reason-of-reactivation} session audit-logger)
        nil
        (catch Exception e
          (log/error e "Reactivation failed for application key" application-key "exception:" e)
          application-key)))
    (do
      (log/warn "Application" application-key "was not inactivated or found - reactivation skipped.")
      application-key)))

(defn mass-inactivate-applications
  "Marks a number of applications as inactivated. Returns keys of applications that were not inactivated."
  [session application-keys reason-of-inactivation audit-logger]
  (log/info "Mass inactivating" (count application-keys) "applications" application-keys)
  (let [not-inactivated-keys (conj [] (doall
                                       (map (partial inactivate-application session reason-of-inactivation audit-logger)
                                            application-keys)))
        not-inactivated-filtered (remove nil? (vec (flatten not-inactivated-keys)))
        inactivated-keys (remove (set not-inactivated-filtered) application-keys)]
    (log/info "Inactivated" (count inactivated-keys) "applications, failed to inactivate" (count not-inactivated-filtered)
              "applications. Inactivated keys:" inactivated-keys "not inactivated keys:" not-inactivated-filtered)
    not-inactivated-filtered))

(defn mass-reactivate-applications
  "Reactivates a number of applications. Returns keys of applications that were not reactivated."
  [session application-keys reason-of-reactivation audit-logger]
  (log/info "Reactivating" (count application-keys) "applications" application-keys)
  (let [not-reactivated-keys (conj [] (doall
                                        (map (partial reactivate-application session reason-of-reactivation audit-logger)
                                             application-keys)))
        not-reactivated-filtered (remove nil? (vec (flatten not-reactivated-keys)))
        reactivated-keys (remove (set not-reactivated-filtered) application-keys)]
    (log/info "Reactivated" (count reactivated-keys) "applications, failed to reactivate" (count not-reactivated-filtered)
              "applications. Reactivated keys:" reactivated-keys "not reactivated keys:" not-reactivated-filtered)
    not-reactivated-filtered))

(defn get-latest-applications-for-kk-payment-processing
  [person-oids haku-oids]
  (exec-db :db queries/yesql-get-latest-applications-for-kk-payment-processing {:person_oids person-oids
                                                                                :haku_oids (vec haku-oids)}))

(defn get-tutu-application
  [application-key]
  (first (exec-db :db queries/yesql-get-tutu-application {:oid application-key})))

(defn get-tutu-applications
  [application-keys]
  (exec-db :db queries/yesql-get-tutu-applications {:oids application-keys}))

(defn get-tutu-application-version-changes [koodisto-cache application-key]
  (let [all-versions         (exec-db :db
                                      queries/yesql-get-tutu-application-versions-with-events
                                      {:application_key application-key})]
    (construct-application-version-changes all-versions (fn [newer-application] {:type (-> newer-application :event_type)
                                                         :virkailijaOid (-> newer-application :virkailija_oid)
                                                         :time (-> newer-application :event_time)}) koodisto-cache)))
