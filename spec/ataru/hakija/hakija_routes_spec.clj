(ns ataru.hakija.hakija-routes-spec
  (:require [ataru.attachment-deadline.attachment-deadline-service :as attachment-deadline-service]
            [ataru.kk-application-payment.kk-application-payment :as payment]
            [ataru.util :as util]
            [ataru.koodisto.koodisto :as koodisto]
            [ataru.applications.application-store :as store]
            [ataru.background-job.job :as job]
            [ataru.files.file-store :as file-store]
            [ataru.fixtures.application :as application-fixtures]
            [ataru.fixtures.db.unit-test-db :as db]
            [ataru.forms.form-store :as form-store]
            [ataru.suoritus.suoritus-service :as suoritus-service]
            [ataru.email.application-email-jobs :as application-email]
            [ataru.hakija.background-jobs.hakija-jobs :as hakija-jobs]
            [ataru.hakija.hakija-form-service :as hakija-form-service]
            [ataru.organization-service.organization-service :as organization-service]
            [ataru.tarjonta-service.hakuaika :as hakuaika]
            [ataru.cache.cache-service :as cache-service]
            [ataru.hakija.hakija-routes :as routes]
            [ataru.hakija.hakija-application-service :as application-service]
            [ataru.applications.application-service :as common-application-service]
            [ataru.config.core :refer [config]]
            [ataru.util.random :as crypto]
            [ataru.time :as t]
            [cheshire.core :as json]
            [ataru.db.db :as ataru-db]
            [ataru.cas-oppija.cas-oppija-session-store :as oss]
            [ataru.feature-config :as fc]
            [ataru.test-utils :as test-utils]
            [ataru.temp-file-storage.temp-file-store :as temp-file-store]
            [ataru.virkailija.authentication.virkailija-session-handoff :as handoff]
            [ataru.virkailija.authentication.virkailija-session-handoff-spec :as handoff-spec]
            [ataru.person-service.person-service :as person-service]
            [clojure.java.jdbc :as jdbc]
            [clojure.string :as str]
            [ring.mock.request :as mock]
            [speclj.core :refer [around before-all should-not should-be-nil before should= should it describe tags]]
            [yesql.core :as sql]
            [ataru.fixtures.form :as form-fixtures]
            [ataru.ohjausparametrit.ohjausparametrit-service :as ohjausparametrit-service]
            [ataru.component-data.kk-application-payment-module :as payment-module]
            [ataru.tarjonta-service.mock-tarjonta-service :as tarjonta-service]))

(declare resp)
(declare yesql-get-application-by-id)

(sql/defqueries "sql/application-queries.sql")

(def ^:private form (atom nil))

(def application-blank-required-field (assoc-in application-fixtures/person-info-form-application [:answers 0 :value] ""))
(def application-invalid-email-field (assoc-in application-fixtures/person-info-form-application [:answers 2 :value] "invalid@email@foo.com"))
(def application-invalid-phone-field (assoc-in application-fixtures/person-info-form-application [:answers 5 :value] "invalid phone number"))
(def application-invalid-ssn-field (assoc-in application-fixtures/person-info-form-application [:answers 8 :value] "010101-123M"))
(def application-invalid-postal-code (assoc-in application-fixtures/person-info-form-application [:answers 10 :value] "0001"))
(def application-invalid-dropdown-value (assoc-in application-fixtures/person-info-form-application [:answers 12 :value] "kuikka"))
(def application-edited-email (assoc-in application-fixtures/person-info-form-application [:answers 2 :value] "edited@foo.com"))
(def application-edited-ssn (assoc-in application-fixtures/person-info-form-application [:answers 8 :value] "020202A0202"))
(def application-for-hakukohde-edited (-> application-fixtures/person-info-form-application-for-hakukohde
                                          (assoc-in [:answers 2 :value] "edited@foo.com")
                                          (assoc-in [:answers 16 :value] ["57af9386-d80c-4321-ab4a-d53619c14a74_edited"])))
(def application-for-hakukohde-email-edited (-> application-fixtures/person-info-form-application-for-hakukohde
                                                (assoc-in [:answers 2 :value] "aku@ankkalinna.com")
                                                (assoc-in [:answers 16 :value] ["57af9386-d80c-4321-ab4a-d53619c14a74_edited"])))
(def application-for-hakukohde-hakukohde-order-edited (-> application-fixtures/person-info-form-application-for-hakukohde
                                                          (assoc :hakukohde [ "1.2.246.562.20.49028196524" "1.2.246.562.20.49028196523"])
                                                          (assoc-in [:answers 17 :value] [ "1.2.246.562.20.49028196524" "1.2.246.562.20.49028196523"])))

(def ^:private audit-log-capture (test-utils/new-capturing-audit-logger))
(def ^:private audit-entries (first audit-log-capture))

(def handler
  (let [form-by-id-cache                     (reify cache-service/Cache
                                               (get-from [_ key]
                                                 (form-store/fetch-by-id (Integer/valueOf key)))
                                               (get-many-from [_ _])
                                               (remove-from [_ _])
                                               (clear-all [_]))
        tarjonta-service                     (tarjonta-service/->MockTarjontaKoutaService)
        organization-service                 (organization-service/new-organization-service)
        ohjausparametrit-service             (ohjausparametrit-service/new-ohjausparametrit-service)
        application-service                  (common-application-service/new-application-service)
        audit-logger                         (second audit-log-capture)
        attachment-deadline-service          (attachment-deadline-service/->AttachmentDeadlineService ohjausparametrit-service)
        koodisto-cache                       (reify cache-service/Cache
                                               (get-from [_ _])
                                               (get-many-from [_ _])
                                               (remove-from [_ _])
                                               (clear-all [_]))
        hakukohderyhma-settings-cache         (reify cache-service/Cache
                                               (get-from [_ _])
                                               (get-many-from [_ _])
                                               (remove-from [_ _])
                                               (clear-all [_]))
        form-by-haku-oid-str-cache-loader    (hakija-form-service/map->FormByHakuOidStrCacheLoader
                                              {:form-by-id-cache         form-by-id-cache
                                               :koodisto-cache           koodisto-cache
                                               :ohjausparametrit-service ohjausparametrit-service
                                               :organization-service     organization-service
                                               :tarjonta-service         tarjonta-service
                                               :hakukohderyhma-settings-cache hakukohderyhma-settings-cache
                                               :attachment-deadline-service   attachment-deadline-service})]
    (-> (routes/new-handler)
        (assoc :tarjonta-service tarjonta-service)
        (assoc :job-runner (job/new-job-runner hakija-jobs/job-definitions))
        (assoc :organization-service organization-service)
        ; Opinto-ohjaajan oikeus tarkistetaan lähtökouluista; testihakemuksella niitä ei ole.
        (assoc :suoritus-service (reify suoritus-service/SuoritusService
                                   (hakemuksen-lahtokoulut [_ _] [])))
        (assoc :ohjausparametrit-service ohjausparametrit-service)
        (assoc :attachment-deadline-service attachment-deadline-service)
        (assoc :application-service application-service)
        (assoc :form-by-id-cache form-by-id-cache)
        (assoc :form-by-haku-oid-str-cache (reify cache-service/Cache
                                             (get-from [_ key]
                                               (.load form-by-haku-oid-str-cache-loader key))
                                             (get-many-from [_ _])
                                             (remove-from [_ _])
                                             (clear-all [_])))
        (assoc :koodisto-cache koodisto-cache)
        (assoc :audit-logger audit-logger)
        (assoc :person-service (person-service/->FakePersonService))
        .start
        :routes)))

(defn- parse-body
  [resp]
  (if-not (nil? (:body resp))
    (assoc resp :body (cond-> (:body resp)
                              (not (string? (:body resp)))
                              slurp
                              true
                              (json/parse-string true)))
    resp))

(defmacro with-response
  [method resp application & body]
  `(let [~resp (-> (mock/request ~method "/hakemus/api/application" (json/generate-string ~application))
                   (mock/content-type "application/json")
                   handler
                   parse-body)]
     ~@body))

(defmacro logout-request-with-response
  [method resp logout-request & body]
  `(let [~resp (-> (mock/request ~method "/hakemus/auth/oppija")
                   (assoc-in [:params] {:logoutRequest ~logout-request})
                   handler
                   parse-body)]
     ~@body))

(defmacro with-get-response
  [secret resp & body]
  `(let [~resp (-> (mock/request :get (str "/hakemus/api/application?secret=" ~secret))
                   (mock/content-type "application/json")
                   handler
                   parse-body)]
     ~@body))

(defmacro with-haku-form-response
  [haku-oid roles resp & body]
  `(let [~resp (-> (mock/request :get (str "/hakemus/api/haku/" ~haku-oid
                                           (when (not-empty ~roles)
                                             (str "?role=" (clojure.string/join
                                                            "&role="
                                                            (map name ~roles))))))
                   (mock/content-type "application/json")
                   handler
                   parse-body)]
     ~@body))

(defn- have-any-application-in-db
  []
  (let [app-count
        (+ (count (store/get-application-heading-list
                   {:hakukohde [(:hakukohde @form)]}
                   {:order-by "created-time"
                    :order    "desc"}))
           (count (store/get-application-heading-list
                   {:form (:key @form)}
                   {:order-by "created-time"
                    :order    "desc"})))]
    (< 0 app-count)))

(defmacro add-failing-post-spec
  [desc fixture]
  `(it ~desc
     (with-response :post resp# ~fixture
       (should= 400 (:status resp#))
       (should-not (have-any-application-in-db)))))

(defn- get-application-by-id [id]
  (first (ataru-db/exec :db yesql-get-application-by-id {:application_id id})))

(defn- have-application-in-db
  [application-id]
  (when-let [actual (get-application-by-id application-id)]
    (= (:form application-fixtures/person-info-form-application) (:form actual))))

(defn- have-application-for-hakukohde-in-db
  [application-id]
  (when-let [actual (get-application-by-id application-id)]
    (= (:form application-fixtures/person-info-form-application-for-hakukohde) (:form actual))))

(defn- cannot-edit? [field] (true? (:cannot-edit field)))

(defn- cannot-view? [field] (true? (:cannot-view field)))

(defn- get-answer
  [application key]
  (->> application
       :content
       :answers
       (filter #(= (:key %) key))
       first
       :value))


(defn- hakuaika-ongoing
  [_ _ _ _]
  (hakuaika/hakuaika-with-label {:on                                  true
                                 :start                               (- (System/currentTimeMillis) (* 2 24 3600 1000))
                                 :end                                 (+ (System/currentTimeMillis) (* 2 24 3600 1000))
                                 :hakukierros-end                     nil
                                 :jatkuva-haku?                       false
                                 :joustava-haku?                      false
                                 :jatkuva-or-joustava-haku?           false
                                 :attachment-modify-grace-period-days (-> config :public-config :attachment-modify-grace-period-days)}))

(defn- hakuaika-ended-within-grace-period
  [_ _ _ _]
  (let [edit-grace-period (-> config :public-config :attachment-modify-grace-period-days)
        start             (* 2 edit-grace-period)
        end               (quot edit-grace-period 2)]
    (hakuaika/hakuaika-with-label {:on                                  false
                                   :start                               (- (System/currentTimeMillis) (* start 24 3600 1000))
                                   :end                                 (- (System/currentTimeMillis) (* end 24 3600 1000))
                                   :hakukierros-end                     nil
                                   :jatkuva-haku?                       false
                                   :joustava-haku?                      false
                                   :jatkuva-or-joustava-haku?           false
                                   :attachment-modify-grace-period-days edit-grace-period})))

(defn- hakuaika-ended-within-grace-period-hakukierros-ongoing
  [_ _ _ _]
  (let [edit-grace-period (-> config :public-config :attachment-modify-grace-period-days)
        start             (* 2 edit-grace-period)
        end               (quot edit-grace-period 2)]
    (hakuaika/hakuaika-with-label {:on                                  false
                                   :start                               (- (System/currentTimeMillis) (* start 24 3600 1000))
                                   :end                                 (- (System/currentTimeMillis) (* end 24 3600 1000))
                                   :hakukierros-end                     (+ (System/currentTimeMillis) (* 2 24 3600 1000))
                                   :jatkuva-haku?                       false
                                   :joustava-haku?                      false
                                   :jatkuva-or-joustava-haku?           false
                                   :attachment-modify-grace-period-days edit-grace-period})))

(defn- hakuaika-ended-grace-period-passed-hakukierros-ongoing
  [_ _ _ _]
  (let [edit-grace-period (-> config :public-config :attachment-modify-grace-period-days)
        start             (* 2 edit-grace-period)
        end               (+ edit-grace-period 1)]
    (hakuaika/hakuaika-with-label {:on                                  false
                                   :start                               (- (System/currentTimeMillis) (* start 24 3600 1000))
                                   :end                                 (- (System/currentTimeMillis) (* end 24 3600 1000))
                                   :hakukierros-end                     (+ (System/currentTimeMillis) (* 2 24 3600 1000))
                                   :jatkuva-haku?                       false
                                   :joustava-haku?                      false
                                   :jatkuva-or-joustava-haku?           false
                                   :attachment-modify-grace-period-days edit-grace-period})))

(defn- hakuaika-jatkuva-haku-ongoing
  [_ _ _ _]
  (hakuaika/hakuaika-with-label {:on                                  true
                                 :start                               (- (System/currentTimeMillis) (* 2 24 3600 1000))
                                 :end                                 nil
                                 :hakukierros-end                     nil
                                 :jatkuva-haku?                       true
                                 :joustava-haku?                      false
                                 :jatkuva-or-joustava-haku?           true
                                 :attachment-modify-grace-period-days (-> config :public-config :attachment-modify-grace-period-days)}))

(defn- get-fields-of-form-without-payment-module [resp]
  (->> resp :body :content
       (filter #(not= (:id %) payment-module/kk-application-payment-wrapper-key))
       util/flatten-form-fields
       (filter util/answerable?)))

(describe "/haku"
  (tags :unit :hakija-routes)

  (around [spec]
    (with-redefs [application-email/start-email-submit-confirmation-job (constantly nil)
                  koodisto/all-koodisto-values                          (constantly #{})]
      (spec)))

  (before
    (let [person-info-form-with-hidden-attachment (update form-fixtures/person-info-form :content concat form-fixtures/form-hidden-attachment)]
      (reset! form (db/init-db-fixture person-info-form-with-hidden-attachment))))

  (it "should get form"
    (with-redefs [hakuaika/hakukohteen-hakuaika hakuaika-ongoing]
      (with-haku-form-response "1.2.246.562.29.65950024186" [:hakija :with-henkilo] resp
        (should= 200 (:status resp))
        (let [fields (get-fields-of-form-without-payment-module resp)]
          (should= (map :id (filter cannot-edit? fields))
                   ["first-name" "preferred-name" "last-name" "nationality" "have-finnish-ssn" "ssn" "birth-date" "gender" "language" "87834771-34da-40a4-a9f6-sensitive"])
           (should= (map :id (filter cannot-view? fields))
                   ["ssn" "birth-date" "87834771-34da-40a4-a9f6-sensitive"])))))

  (it "should get form as virkailija"
    (with-redefs [hakuaika/hakukohteen-hakuaika hakuaika-ongoing]
      (with-haku-form-response "1.2.246.562.29.65950024186" [:virkailija :with-henkilo] resp
        (should= 200 (:status resp))
        (let [fields (get-fields-of-form-without-payment-module resp)]
          (should= (map :id (remove cannot-edit? fields))
                   ["hakukohteet" "birthplace" "passport-number" "national-id-number" "email" "phone" "country-of-residence" "address" "postal-code" "postal-office" "home-town" "city" "b0839467-a6e8-4294-b5cc-830756bbda8a" "164954b5-7b23-4774-bd44-dee14071316b" "87834771-34da-40a4-a9f6-sensitive" "164954b5-7b23-4774-bd44-hidden"])
          (should= (map :id (filter cannot-edit? fields))
                   ["first-name" "preferred-name" "last-name" "nationality" "have-finnish-ssn" "ssn" "birth-date" "gender" "language"])
          (should= (map :id (filter cannot-view? fields))
                   [])))))

  (it "should get form as virkailija without henkilo"
    (with-redefs [hakuaika/hakukohteen-hakuaika hakuaika-ongoing]
      (with-haku-form-response "1.2.246.562.29.65950024186" [:virkailija] resp
        (should= 200 (:status resp))
        (let [fields (get-fields-of-form-without-payment-module resp)]
          (should= (map :id (remove cannot-edit? fields))
                   ["hakukohteet" "first-name" "preferred-name" "last-name" "nationality" "have-finnish-ssn" "ssn" "birth-date" "gender" "birthplace" "passport-number" "national-id-number" "email" "phone" "country-of-residence" "address" "postal-code" "postal-office" "home-town" "city" "language" "b0839467-a6e8-4294-b5cc-830756bbda8a" "164954b5-7b23-4774-bd44-dee14071316b" "87834771-34da-40a4-a9f6-sensitive" "164954b5-7b23-4774-bd44-hidden"])
          (should= (map :id (filter cannot-edit? fields))
                   [])
          (should= (map :id (filter cannot-view? fields))
                   [])))))

  (it "should get form with dynamic kk payment info as hakija"
      (with-redefs [hakuaika/hakukohteen-hakuaika hakuaika-ongoing]
        (with-haku-form-response "1.2.246.562.29.65950024186" [:hakija :with-henkilo] resp
           (should= 200 (:status resp))
           (let [payment-properties (->> resp :body :properties :payment)]
             (should-not (empty? payment-properties))
             (should= "payment-type-kk" (:type payment-properties))
             (should= "100.00" (:processing-fee payment-properties))
             (should= nil (:decision-fee payment-properties))))))

  (it "should get form with dynamic kk payment info as virkailija without henkilo"
      (with-redefs [hakuaika/hakukohteen-hakuaika hakuaika-ongoing]
        (with-haku-form-response "1.2.246.562.29.65950024186" [:virkailija] resp
           (should= 200 (:status resp))
           (let [payment-properties (->> resp :body :properties :payment)]
             (should-not (empty? payment-properties))
             (should= "payment-type-kk" (:type payment-properties))
             (should= "100.00" (:processing-fee payment-properties))
             (should= nil (:decision-fee payment-properties))))))

  (it "should get application with hakuaika ended"
    (with-redefs [hakuaika/hakukohteen-hakuaika hakuaika-ended-within-grace-period]
      (with-haku-form-response "1.2.246.562.29.65950024186" [:hakija :with-henkilo] resp
        (should= 200 (:status resp))
        (let [fields (get-fields-of-form-without-payment-module resp)]
          (should= (map :id (remove cannot-edit? fields))
                   ["164954b5-7b23-4774-bd44-dee14071316b" "164954b5-7b23-4774-bd44-hidden"])
          (should= (map :id (filter cannot-edit? fields))
                   ["hakukohteet" "first-name" "preferred-name" "last-name" "nationality" "have-finnish-ssn" "ssn" "birth-date" "gender" "birthplace" "passport-number" "national-id-number" "email" "phone" "country-of-residence" "address" "postal-code" "postal-office" "home-town" "city" "language" "b0839467-a6e8-4294-b5cc-830756bbda8a" "87834771-34da-40a4-a9f6-sensitive"])
          (should= (map :id (filter cannot-view? fields))
                   ["ssn" "birth-date" "87834771-34da-40a4-a9f6-sensitive"])))))

  (it "should get application with hakuaika ended as virkailija"
    (with-redefs [hakuaika/hakukohteen-hakuaika hakuaika-ended-within-grace-period]
      (with-haku-form-response "1.2.246.562.29.65950024186" [:virkailija :with-henkilo] resp
        (should= 200 (:status resp))
        (let [fields (get-fields-of-form-without-payment-module resp)]
          (should= (map :id (remove cannot-edit? fields))
                   ["hakukohteet" "birthplace" "passport-number" "national-id-number" "email" "phone" "country-of-residence" "address" "postal-code" "postal-office" "home-town" "city" "b0839467-a6e8-4294-b5cc-830756bbda8a" "164954b5-7b23-4774-bd44-dee14071316b" "87834771-34da-40a4-a9f6-sensitive" "164954b5-7b23-4774-bd44-hidden"])
          (should= (map :id (filter cannot-edit? fields))
                   ["first-name" "preferred-name" "last-name" "nationality" "have-finnish-ssn" "ssn" "birth-date" "gender" "language"])
          (should= (map :id (filter cannot-view? fields))
                   [])))))

  (it "should get application with hakuaika ended but hakukierros ongoing"
    (with-redefs [hakuaika/hakukohteen-hakuaika hakuaika-ended-grace-period-passed-hakukierros-ongoing]
      (with-haku-form-response "1.2.246.562.29.65950024186" [:hakija :with-henkilo] resp
        (should= 200 (:status resp))
        (let [fields (get-fields-of-form-without-payment-module resp)]
          (should= (map :id (remove cannot-edit? fields))
                   ["birthplace" "passport-number" "national-id-number" "email" "phone" "country-of-residence" "address" "postal-code" "postal-office" "home-town" "city"])
          (should= (map :id (filter cannot-edit? fields))
                   ["hakukohteet" "first-name" "preferred-name" "last-name" "nationality" "have-finnish-ssn" "ssn" "birth-date" "gender" "language" "b0839467-a6e8-4294-b5cc-830756bbda8a" "164954b5-7b23-4774-bd44-dee14071316b" "87834771-34da-40a4-a9f6-sensitive" "164954b5-7b23-4774-bd44-hidden"])
          (should= (map :id (filter cannot-view? fields))
                   ["ssn" "birth-date" "87834771-34da-40a4-a9f6-sensitive"])))))

  (it "should get application with hakuaika ended but hakukierros ongoing as virkailija"
    (with-redefs [hakuaika/hakukohteen-hakuaika hakuaika-ended-grace-period-passed-hakukierros-ongoing]
      (with-haku-form-response "1.2.246.562.29.65950024186" [:virkailija :with-henkilo] resp
        (should= 200 (:status resp))
        (let [fields (get-fields-of-form-without-payment-module resp)]
          (should= (map :id (remove cannot-edit? fields))
                   ["hakukohteet" "birthplace" "passport-number" "national-id-number" "email" "phone" "country-of-residence" "address" "postal-code" "postal-office" "home-town" "city" "b0839467-a6e8-4294-b5cc-830756bbda8a" "164954b5-7b23-4774-bd44-dee14071316b" "87834771-34da-40a4-a9f6-sensitive" "164954b5-7b23-4774-bd44-hidden"])
          (should= (map :id (filter cannot-edit? fields))
                   ["first-name" "preferred-name" "last-name" "nationality" "have-finnish-ssn" "ssn" "birth-date" "gender" "language"])
          (should= (map :id (filter cannot-view? fields))
                   []))))))

(describe "/application"
  (tags :unit :hakija-routes)

  (describe "POST application"
            (around [spec]
              (with-redefs [application-email/start-email-submit-confirmation-job (constantly nil)
                            hakuaika/hakukohteen-hakuaika                         hakuaika-ongoing
                            koodisto/all-koodisto-values                          (fn [_ uri _ _]
                                                                                    (case uri
                                                                                      "maatjavaltiot2"
                                                                                      #{"246"}
                                                                                      "kunta"
                                                                                      #{"273"}
                                                                                      "sukupuoli"
                                                                                      #{"1" "2"}
                                                                                      "kieli"
                                                                                      #{"FI" "SV" "EN"}))]
                (spec)))

    (before
      (let [person-info-form-with-hidden-attachment (update form-fixtures/person-info-form :content concat form-fixtures/form-hidden-attachment)]
        (reset! form (db/init-db-fixture person-info-form-with-hidden-attachment))))

    (it "should validate application for hakukohde and do not contain hidden attachment"
        (with-redefs [hakuaika/hakukohteen-hakuaika hakuaika-ongoing]
          (with-response :post resp application-fixtures/person-info-form-application-for-hakukohde
            (should= 200 (:status resp))
            (should (have-application-for-hakukohde-in-db (get-in resp [:body :id]))))))

    (it "should validate application"
        (with-response :post resp application-fixtures/person-info-form-application
          (should= 200 (:status resp))
          (should (have-application-in-db (get-in resp [:body :id])))))

    (it "should validate application for hakukohde"
        (with-response :post resp application-fixtures/person-info-form-application-for-hakukohde
          (should= 200 (:status resp))
          (should (have-application-for-hakukohde-in-db (get-in resp [:body :id])))))

    (it "should not validate application with extra answers"
        (with-response :post resp application-fixtures/person-info-form-application-with-extra-answer
          (should= 400 (:status resp))
          (should= {:code "application-validation-failed-error"
                    :failures {:extra-answers ["extra-answer-key"]}} (:body resp))))

    (it "should sanitize application answer for malicious input"
        (with-response :post resp application-fixtures/person-info-form-application-with-malicious-input
          (should= 200 (:status resp))))

    (add-failing-post-spec "should not validate form with blank required field" application-blank-required-field)

    (add-failing-post-spec "should not validate form with invalid email field" application-invalid-email-field)

    (add-failing-post-spec "should not validate form with invalid phone field" application-invalid-phone-field)

    (add-failing-post-spec "should not validate form with invalid ssn field" application-invalid-ssn-field)

    (add-failing-post-spec "should not validate form with invalid postal code field" application-invalid-postal-code)

    (it "should not validate form with invalid dropdown field"
        (with-redefs [koodisto/all-koodisto-values (constantly #{"Some-koodi"})]
          (with-response :post resp application-invalid-dropdown-value
            (should= 400 (:status resp))
            (should-not (have-any-application-in-db)))))

    (it "should validate answers based on actual form options instead of koodisto-source if available"
        (with-redefs [koodisto/all-koodisto-values (constantly #{"Some-koodi"})]
          (db/init-db-fixture form-fixtures/form-with-koodisto-source)
          (with-response :post resp application-fixtures/application-with-koodisto-form
            (should= 200 (:status resp))
            (let [id (get-in resp [:body :id])
                  actual (get-application-by-id id)]
              (should= (:form application-fixtures/application-with-koodisto-form) (:form actual)))))))

  (describe "GET application"
    (around [spec]
      (with-redefs [application-email/start-email-submit-confirmation-job (constantly nil)
                    hakuaika/hakukohteen-hakuaika                         hakuaika-ongoing
                    koodisto/all-koodisto-values                          (fn [_ uri _ _]
                                                                                    (case uri
                                                                                      "maatjavaltiot2"
                                                                                      #{"246"}
                                                                                      "kunta"
                                                                                      #{"273"}
                                                                                      "sukupuoli"
                                                                                      #{"1" "2"}
                                                                                      "kieli"
                                                                                      #{"FI" "SV" "EN"}))
                    file-store/get-metadata                               (fn [_ keys]
                                                                            (mapv #(hash-map
                                                                                    :key %
                                                                                    :content-type "plain/text"
                                                                                    :filename "tiedosto.txt"
                                                                                    :size 1
                                                                                    :virus-scan-status "done"
                                                                                    :final true
                                                                                    :uploaded (t/now))
                                                                                  keys))]
        (spec)))

    (before-all
      (reset! form (db/init-db-fixture form-fixtures/person-info-form)))

    (it "should create"
        (with-redefs [crypto/url-part (constantly "12345")]
          (with-response :post resp application-fixtures/person-info-form-application-for-hakukohde
                         (should= 200 (:status resp))
                         (should (have-application-in-db (get-in resp [:body :id]))))))

    (it "should not get application with wrong secret"
      (with-get-response "asdfasfas" resp
        (should= 404 (:status resp))))

    (it "should get application"
      (with-redefs [hakuaika/hakukohteen-hakuaika hakuaika-ongoing]
        (with-get-response "12345" resp
          (should= 200 (:status resp)))))

    (it "should get application with hakuaika ended"
      (with-redefs [hakuaika/hakukohteen-hakuaika hakuaika-ended-within-grace-period]
        (with-get-response "12345" resp
          (should= 200 (:status resp)))))

    (it "should get application with hakuaika ended but hakukierros ongoing"
      (with-redefs [hakuaika/hakukohteen-hakuaika hakuaika-ended-grace-period-passed-hakukierros-ongoing]
        (with-get-response "12345" resp
          (should= 200 (:status resp)))))

    (it "should get application with hakuaika ended but field deadline extended"
      (with-redefs [hakuaika/hakukohteen-hakuaika      hakuaika-ended-grace-period-passed-hakukierros-ongoing
                    attachment-deadline-service/get-field-deadlines (fn [_]
                                                         [{:field-id      "b0839467-a6e8-4294-b5cc-830756bbda8a"
                                                           :deadline      (t/plus (t/now) (t/days 1))
                                                           :last-modified (t/now)}])]
        (with-get-response "12345" resp
          (should= 200 (:status resp))
          (should-not (-> (get-in resp [:body :form])
                          util/form-fields-by-id
                          (get-in [:b0839467-a6e8-4294-b5cc-830756bbda8a
                                   :cannot-edit]))))))

    (it "should get application with hakuaika ended and field deadline passed"
      (with-redefs [hakuaika/hakukohteen-hakuaika      hakuaika-ended-grace-period-passed-hakukierros-ongoing
                    attachment-deadline-service/get-field-deadlines (fn [_]
                                                         [{:field-id      "b0839467-a6e8-4294-b5cc-830756bbda8a"
                                                           :deadline      (t/minus (t/now) (t/days 1))
                                                           :last-modified (t/now)}])]
        (with-get-response "12345" resp
          (should= 200 (:status resp))
          (should (-> (get-in resp [:body :form])
                      util/form-fields-by-id
                      (get-in [:b0839467-a6e8-4294-b5cc-830756bbda8a
                               :cannot-edit]))))))

    (it "should hide answer for question marked as sensitive-answer"
      (with-get-response "12345" resp
        (should= 200 (:status resp))
        (should (-> (get-in resp [:body :application])
                  (get-answer "87834771-34da-40a4-a9f6-sensitive")
                  nil?))))

    (it "should get application's kk payment data"
        (with-redefs [hakuaika/hakukohteen-hakuaika hakuaika-ongoing]
          (with-get-response "12345" resp
            (let [application-id (get-in resp [:body :application :id])
                  application-key (get-in resp [:body :application :key])]
              (store/add-person-oid application-id "1.2.3.4.5.6")
              (payment/set-application-fee-required application-key nil)
              (with-get-response "12345" resp
                (should= 200 (:status resp))
                (should= {:application-key application-key
                          :state           (:awaiting payment/all-states)
                          :reason          nil}
                         (select-keys
                           (get-in resp [:body :kk-payment :payment])
                           [:application-key :state :reason]))))))))

          (describe "PUT application"
    (around [spec]
      (with-redefs [application-email/start-email-submit-confirmation-job (constantly nil)
                    application-email/start-email-edit-confirmation-job   (constantly nil)
                    application-service/remove-orphan-attachments         (fn [_ _ _])
                    hakuaika/hakukohteen-hakuaika                         hakuaika-ongoing
                    koodisto/all-koodisto-values                          (fn [_ uri _ _]
                                                                            (case uri
                                                                              "maatjavaltiot2"
                                                                              #{"246"}
                                                                              "kunta"
                                                                              #{"273"}
                                                                              "sukupuoli"
                                                                              #{"1" "2"}
                                                                              "kieli"
                                                                              #{"FI" "SV" "EN"}))]
        (spec)))

    (before-all
      (reset! form (db/init-db-fixture form-fixtures/person-info-form)))

    (it "should create"
      (with-redefs [crypto/url-part (constantly "0000000010")]
        (with-response :post resp application-fixtures/person-info-form-application
          (should= 200 (:status resp))
          (should (have-application-in-db (get-in resp [:body :id]))))))

    (it "should edit application"
      (with-redefs [crypto/url-part (constantly "0000000011")]
        (with-response :put resp (merge application-edited-email {:secret "0000000010"})
          (should= 200 (:status resp))
          (let [id          (-> resp :body :id)
                application (get-application-by-id id)]
            (should= "edited@foo.com" (get-answer application "email"))))))

    (it "should not allow editing ssn"
      (with-redefs [crypto/url-part (constantly "0000000012")]
        (with-response :put resp (merge application-edited-ssn {:secret "0000000011"})
          (should= 200 (:status resp))
          (let [id          (-> resp :body :id)
                application (get-application-by-id id)]
            (should= "010101A123N" (get-answer application "ssn"))))))

    (it "should create for hakukohde with hakukohde order check"
      (with-redefs [hakuaika/hakukohteen-hakuaika hakuaika-ongoing
                    crypto/url-part (constantly "0000000013")]
        (with-response :post resp application-fixtures/person-info-form-application-for-hakukohde
          (should= 200 (:status resp))
          (should (have-application-in-db (get-in resp [:body :id])))
          (should= ["1.2.246.562.20.49028196523" "1.2.246.562.20.49028196524"]
                   (->> (get-application-by-id (-> resp :body :id))
                        :content
                        :answers
                        (filter #(= "hakukohteet" (:key %)))
                        first
                        :value)))))

    (it "should change hakukohde order"
      (with-response :put resp (merge application-for-hakukohde-hakukohde-order-edited {:secret "0000000013"})
        (should= 200 (:status resp))
        (should= ["1.2.246.562.20.49028196524" "1.2.246.562.20.49028196523"]
                 (->> (get-application-by-id (-> resp :body :id))
                      :content
                      :answers
                      (filter #(= "hakukohteet" (:key %)))
                      first
                      :value)))))

  (describe "PUT application after hakuaika ended"
    (around [spec]
      (with-redefs [application-email/start-email-submit-confirmation-job (constantly nil)
                    application-email/start-email-edit-confirmation-job   (constantly nil)
                    application-service/remove-orphan-attachments         (fn [_ _ _])
                    koodisto/all-koodisto-values                          (fn [_ uri _ _]
                                                                            (case uri
                                                                              "maatjavaltiot2"
                                                                              #{"246"}
                                                                              "kunta"
                                                                              #{"273"}
                                                                              "sukupuoli"
                                                                              #{"1" "2"}
                                                                              "kieli"
                                                                              #{"FI" "SV" "EN"}))]
        (spec)))

    (before-all
      (reset! form (db/init-db-fixture form-fixtures/person-info-form)))

    (it "should create"
      (with-redefs [hakuaika/hakukohteen-hakuaika hakuaika-ongoing
                    crypto/url-part (constantly "0000000020")]
        (with-response :post resp application-fixtures/person-info-form-application-for-hakukohde
          (should= 200 (:status resp))
          (should (have-application-in-db (get-in resp [:body :id]))))))

    (it "should allow application edit after hakuaika within 10 days and only changes to attachments and limited person info"
      (with-redefs [hakuaika/hakukohteen-hakuaika hakuaika-ended-within-grace-period-hakukierros-ongoing
                    crypto/url-part (constantly "0000000021")]
        (with-response :put resp (merge application-for-hakukohde-edited {:secret "0000000020"})
          (should= 200 (:status resp))
          (let [id          (-> resp :body :id)
                application (get-application-by-id id)]
            (should= "FI" (get-answer application "language"))
            (should= "edited@foo.com" (get-answer application "email"))
            (should= ["57af9386-d80c-4321-ab4a-d53619c14a74_edited"]
                     (get-answer application "164954b5-7b23-4774-bd44-dee14071316b"))))))

    (it "should allow application edit after grace period and only changes to limited person info"
      (with-redefs [hakuaika/hakukohteen-hakuaika hakuaika-ended-grace-period-passed-hakukierros-ongoing
                    crypto/url-part (constantly "0000000022")]
        (with-response :put resp (merge application-for-hakukohde-email-edited {:secret "0000000021"})
          (should= 200 (:status resp))
          (let [id          (-> resp :body :id)
                application (get-application-by-id id)]
            (should= "FI" (get-answer application "language"))
            (should= "aku@ankkalinna.com" (get-answer application "email"))
            (should= ["57af9386-d80c-4321-ab4a-d53619c14a74_edited"]
                     (get-answer application "164954b5-7b23-4774-bd44-dee14071316b"))))))

    (it "should disallow application edit after grace period to attachments"
      (with-redefs [hakuaika/hakukohteen-hakuaika hakuaika-ended-grace-period-passed-hakukierros-ongoing
                    crypto/url-part (constantly "0000000023")]
        (with-response :put resp (merge application-fixtures/person-info-form-application-for-hakukohde {:secret "0000000022"})
          (should= 400 (:status resp))
          (should= "attachment-deadline-passed" (get-in resp [:body :code])))))

    (it "should disallow application edit after grace period to attachment with extended field deadline that has passed"
      (with-redefs [hakuaika/hakukohteen-hakuaika      hakuaika-ended-grace-period-passed-hakukierros-ongoing
                    attachment-deadline-service/get-field-deadlines (fn [_]
                                                         [{:field-id      "164954b5-7b23-4774-bd44-dee14071316b"
                                                           :deadline      (t/minus (t/now) (t/days 1))
                                                           :last-modified (t/now)}])
                    crypto/url-part                    (constantly "0000000023")]
        (with-response :put resp (merge application-fixtures/person-info-form-application-for-hakukohde {:secret "0000000022"})
          (should= 400 (:status resp))
          (should= "attachment-deadline-passed" (get-in resp [:body :code])))))

    (it "should disallow attachment edit with generic error code when application is in processing in jatkuva haku"
      (with-redefs [hakuaika/hakukohteen-hakuaika     hakuaika-jatkuva-haku-ongoing
                    util/application-in-processing? (constantly true)
                    crypto/url-part                 (constantly "0000000023")]
        (with-response :put resp (merge application-fixtures/person-info-form-application-for-hakukohde {:secret "0000000022"})
          (should= 400 (:status resp))
          (should= "internal-server-error" (get-in resp [:body :code]))
          (should= "Cannot edit attachment" (get-in resp [:body :failures :164954b5-7b23-4774-bd44-dee14071316b])))))

    (it "should allow application edit after grace period to attachment with extended field deadline"
      (with-redefs [hakuaika/hakukohteen-hakuaika      hakuaika-ended-grace-period-passed-hakukierros-ongoing
                    attachment-deadline-service/get-field-deadlines (fn [_]
                                                         [{:field-id      "164954b5-7b23-4774-bd44-dee14071316b"
                                                           :deadline      (t/plus (t/now) (t/days 1))
                                                           :last-modified (t/now)}])
                    crypto/url-part                    (constantly "0000000023")]
        (with-response :put resp (merge application-fixtures/person-info-form-application-for-hakukohde {:secret "0000000022"})
          (should= 200 (:status resp))
          (let [id          (-> resp :body :id)
                application (get-application-by-id id)]
            (should= ["57af9386-d80c-4321-ab4a-d53619c14a74"]
                     (get-answer application "164954b5-7b23-4774-bd44-dee14071316b")))))))

  (describe "PUT application with empty answers"
    (it "should work"
      (reset! form (db/init-db-fixture form-fixtures/person-info-form-with-more-questions))
      (with-redefs [application-email/start-email-submit-confirmation-job (constantly nil)
                    application-email/start-email-edit-confirmation-job   (constantly nil)
                    application-service/remove-orphan-attachments         (fn [_ _ _])
                    koodisto/all-koodisto-values                          (fn [_ uri _ _]
                                                                            (case uri
                                                                              "maatjavaltiot2"
                                                                              #{"246"}
                                                                              "kunta"
                                                                              #{"273"}
                                                                              "sukupuoli"
                                                                              #{"1" "2"}
                                                                              "kieli"
                                                                              #{"FI" "SV" "EN"}))]
        (with-redefs [hakuaika/hakukohteen-hakuaika hakuaika-ongoing
                      crypto/url-part (constantly "0000000023")]
          (with-response :post resp application-fixtures/person-info-form-application-with-empty-answers
            (should= 200 (:status resp))))
        (with-redefs [hakuaika/hakukohteen-hakuaika hakuaika-ended-grace-period-passed-hakukierros-ongoing
                      crypto/url-part (constantly "0000000024")]
          (with-response :put resp (merge application-fixtures/person-info-form-application-with-empty-answers {:secret "0000000023"})
            (should= 200 (:status resp)))))))

  (describe "Tests for a more complicated form"
    (around [spec]
      (with-redefs [application-email/start-email-submit-confirmation-job (constantly nil)
                    application-email/start-email-edit-confirmation-job   (constantly nil)
                    application-service/remove-orphan-attachments         (fn [_ _ _])
                    hakuaika/hakukohteen-hakuaika                         hakuaika-ongoing
                    koodisto/all-koodisto-values                          (fn [_ uri _ _]
                                                                            (case uri
                                                                              "maatjavaltiot2"
                                                                              #{"246"}
                                                                              "kunta"
                                                                              #{"273"}
                                                                              "sukupuoli"
                                                                              #{"1" "2"}
                                                                              "kieli"
                                                                              #{"FI" "SV" "EN"}))]
        (spec)))

    (before-all
      (reset! form (db/init-db-fixture form-fixtures/person-info-form-with-more-questions)))

    (it "should not create"
      (with-response :post resp application-fixtures/person-info-form-application
        (should= 400 (:status resp))
        (should= {:failures {:adjacent-answer-1            nil
                             :repeatable-required          nil
                             :more-questions-attachment-id nil}
                  :code "application-validation-failed-error"}
                 (:body resp))))

    (it "should create"
      (with-redefs [crypto/url-part (constantly "0000000030")]
        (with-response :post resp application-fixtures/person-info-form-application-with-more-answers
          (should= 200 (:status resp))
          (should (have-application-in-db (get-in resp [:body :id]))))))

    (it "should update answers"
      (with-redefs [crypto/url-part (constantly "0000000031")]
        (with-response :put resp (merge application-fixtures/person-info-form-application-with-modified-answers {:secret "0000000030"})
          (should= 200 (:status resp))
          (let [id          (-> resp :body :id)
                application (get-application-by-id id)]
            (should= "Toistuva pakollinen 4" (last (get-answer application "repeatable-required")))
            (should= ["modified-attachment-id"] (get-answer application "more-questions-attachment-id"))
            (should= "Vierekkäinen vastaus 2" (get-answer application "adjacent-answer-2"))
            (should= "toka vaihtoehto" (get-answer application "more-answers-dropdown-id"))))))

    (it "should not update dropdown answer when required followups are not answered"
      (with-response :put resp (-> application-fixtures/person-info-form-application-with-modified-answers
                                   (assoc-in [:answers 19 :value] "eka vaihtoehto")
                                   (merge {:secret "0000000031"}))
        (should= 400 (:status resp))
        (should= {:failures {:dropdown-followup-2 nil}
                  :code "application-validation-failed-error"} (:body resp))))

    (it "should update dropdown answer"
      (with-response :put resp (merge application-fixtures/person-info-form-application-with-more-modified-answers {:secret "0000000031"})
        (should= 200 (:status resp))
        (let [id          (-> resp :body :id)
              application (get-application-by-id id)]
          (should= "eka vaihtoehto" (get-answer application "more-answers-dropdown-id"))
          (should= ["followup-attachment"] (get-answer application "dropdown-followup-1"))
          (should= "toka" (get-answer application "dropdown-followup-2"))))))

  (describe "Form with followup questions inside a question group"
    (around [spec]
      (with-redefs [application-email/start-email-submit-confirmation-job (constantly nil)
                    application-email/start-email-edit-confirmation-job   (constantly nil)
                    application-service/remove-orphan-attachments         (fn [_ _ _])
                    hakuaika/hakukohteen-hakuaika                         hakuaika-ongoing
                    koodisto/all-koodisto-values                          (fn [_ uri _ _]
                                                                            (case uri
                                                                              "maatjavaltiot2"
                                                                              #{"246"}
                                                                              "kunta"
                                                                              #{"273"}
                                                                              "sukupuoli"
                                                                              #{"1" "2"}
                                                                              "kieli"
                                                                              #{"FI" "SV" "EN"}))]
        (spec)))

    (before-all
     (reset! form (db/init-db-fixture form-fixtures/form-with-followup-inside-a-question-group)))

    (it "should not validate if answer to a non-visible repeat of a question"
      (with-response :post resp (update application-fixtures/form-with-followup-inside-a-question-group-application
                                        :answers concat [{:key       "choice"
                                                          :value     [["0"] ["1"]]
                                                          :fieldType "singleChoice"}
                                                         {:key       "text"
                                                          :value     [[""] [""]]
                                                          :fieldType "textField"}])
        (should= 400 (:status resp))
        (should= {:failures {:text {:key "text" :value [[""] [""]] :fieldType "textField" :original-value nil}}
                  :code     "application-validation-failed-error"}
                 (:body resp))))

    (it "should validate if no answer to a non-visible repeat of a question"
      (with-response :post resp (update application-fixtures/form-with-followup-inside-a-question-group-application
                                        :answers concat [{:key       "choice"
                                                          :value     [["0"] ["1"]]
                                                          :fieldType "singleChoice"}
                                                         {:key       "text"
                                                          :value     [[""] nil]
                                                          :fieldType "textField"}])
        (should= 200 (:status resp)))))

    (describe "cas-oppija-tests"
      (around [spec]
              (with-redefs []
                (spec)))
      (before-all
        (reset! form (db/init-db-fixture form-fixtures/form-with-followup-inside-a-question-group))
        (db/init-oppija-session-to-db "ST-6778-thisticketiknow-cas.1234567890ac" {:data {:fields {"email" "masa@kajaani.com"}}}))
      (it "CAS-OPPIJA LOGOUT should return 200 if session successfully found and deleted"
          (logout-request-with-response :post resp
                                        "<samlp:LogoutRequest
                                           xmlns:samlp= \"urn:oasis:names:tc:SAML:2.0:protocol\"
                                           xmlns:saml= \"urn:oasis:names:tc:SAML:2.0:assertion\"
                                           ID= \"some-id\"
                                           Version= \"2.0\"
                                           IssueInstant= \"2019-09-12\" >
                                           <samlp:SessionIndex>
                                             ST-6778-thisticketiknow-cas.1234567890ac
                                           </samlp:SessionIndex>
                                         </samlp:LogoutRequest>"
                                        (should= 200 (:status resp))))
      (it "CAS-OPPIJA LOGOUT should return 404 if session with ticket not found"
          (logout-request-with-response :post resp
                                        "<samlp:LogoutRequest
                                                           xmlns:samlp= \"urn:oasis:names:tc:SAML:2.0:protocol\"
                                                           xmlns:saml= \"urn:oasis:names:tc:SAML:2.0:assertion\"
                                                           ID= \"some-id\"
                                                           Version= \"2.0\"
                                                           IssueInstant= \"2019-09-12\" >
                                                           <samlp:SessionIndex>
                                                             ST-6778-strangeticketthathasneverbeenusedbefore-cas.1234567890ac
                                                           </samlp:SessionIndex>
                                                         </samlp:LogoutRequest>"
                                        (should= 404 (:status resp))))))


(defn- oppija-request
  [method path session-key & [body user-agent]]
  (cond-> (mock/request method path (some-> body json/generate-string))
    true                (mock/content-type "application/json")
    true                (mock/header "user-agent" (or user-agent "oppija-browser"))
    (some? session-key) (mock/header "cookie" (str "oppija-session=" session-key))))

(defn- persist-oppija-session! [session-key auth-type person-oid & [fields eidas-id]]
  (oss/delete-session-by-key! session-key)
  (oss/persist-session! session-key (str "ST-" session-key) {:auth-type  auth-type
                                                             :person-oid person-oid
                                                             :eidas-id   eidas-id
                                                             :fields     (or fields {})}
                        "oppija-browser"))

(defn- set-application-owner! [application-key person-oid tunnistautuminen]
  (jdbc/with-db-transaction [conn {:datasource (ataru-db/get-datasource :db)}]
    (jdbc/execute! conn ["UPDATE applications SET person_oid = ?, tunnistautuminen = ?::jsonb WHERE key = ?"
                         person-oid (json/generate-string tunnistautuminen) application-key])))

(defn- latest-tunnistautuminen [application-key]
  (jdbc/with-db-transaction [conn {:datasource (ataru-db/get-datasource :db)}]
    (-> (jdbc/query conn ["SELECT tunnistautuminen FROM applications WHERE key = ? ORDER BY id DESC LIMIT 1"
                          application-key])
        first
        :tunnistautuminen)))

(def ^:private oppija-application-key (atom nil))

(defmacro ^:private with-oppija-route-redefs [& body]
  `(with-redefs [fc/feature-enabled?                                    (let [feature-enabled?# fc/feature-enabled?]
                                                                          (fn [feature#]
                                                                            (or (= :hakeminen-tunnistautuneena feature#)
                                                                                (feature-enabled?# feature#))))
                 application-email/start-email-submit-confirmation-job (constantly nil)
                 application-email/start-email-edit-confirmation-job   (constantly nil)
                 application-service/remove-orphan-attachments         (fn [~'_ ~'_ ~'_])
                 hakuaika/hakukohteen-hakuaika                         hakuaika-ongoing
                 file-store/get-metadata                               (fn [~'_ ~'_] [])
                 koodisto/all-koodisto-values                          (fn [~'_ uri# ~'_ ~'_]
                                                                         (case uri#
                                                                           "maatjavaltiot2" #{"246"}
                                                                           "kunta" #{"273" "091"}
                                                                           "sukupuoli" #{"1" "2"}
                                                                           "kieli" #{"FI" "SV" "EN"}))]
     ~@body))

(defn- oppija-edit-body
  "Muokattu hakemus sessiolla tallennettavaksi. Testiaineiston kiinteä :id jätetään pois, koska palvelin hylkää
   tallennuksen, jos id ei ole hakemuksen viimeisin versio."
  []
  (-> application-edited-email
      (dissoc :id)
      (assoc :key @oppija-application-key)))

(describe "oppija session application routes"
  (tags :unit :hakija-routes)

  (around [spec]
    (with-oppija-route-redefs (spec)))

  (before-all
    (reset! form (db/init-db-fixture form-fixtures/person-info-form))
    (with-oppija-route-redefs
      (let [resp (-> (mock/request :post "/hakemus/api/application"
                                   (json/generate-string application-fixtures/person-info-form-application))
                     (mock/content-type "application/json")
                     handler
                     parse-body)]
        (should= 200 (:status resp))
        (reset! oppija-application-key (:key (get-application-by-id (-> resp :body :id))))))
    (persist-oppija-session! "oppija-owner" "strong" "1.2.3.4.5.6"
                             {:ssn        {:value "010101A123N" :locked true}
                              :first-name {:value "Aku Petteri Vtj" :locked true}})
    (persist-oppija-session! "oppija-other" "strong" "1.2.3.4.5.7"
                             {:ssn {:value "020202A0202" :locked true}})
    (persist-oppija-session! "oppija-weak" "weak" "1.2.3.4.5.6"))

  (before
    (set-application-owner! @oppija-application-key "1.2.3.4.5.6" {:session {:data {:auth-type "strong"}}}))

  (it "requires an oppija session to get the application"
    (let [resp (parse-body (handler (oppija-request :get (str "/hakemus/api/oppija/application/" @oppija-application-key) nil)))]
      (should= 401 (:status resp))))

  (it "gets the application of the logged in oppija"
    (reset! audit-entries [])
    (let [resp (parse-body (handler (oppija-request :get (str "/hakemus/api/oppija/application/" @oppija-application-key) "oppija-owner")))]
      (should= 200 (:status resp))
      (should= @oppija-application-key (get-in resp [:body :application :key]))
      (should (some #(= "1.2.3.4.5.6" (get-in % [:user :oid])) @audit-entries))))

  (it "gets the application of a duplicate person of the logged in oppija"
    (set-application-owner! @oppija-application-key "1.2.3.4.5.62" {})
    (let [resp (handler (oppija-request :get (str "/hakemus/api/oppija/application/" @oppija-application-key) "oppija-owner"))]
      (should= 200 (:status resp))))

  (it "gets the application by ssn when the application has no person yet"
    (set-application-owner! @oppija-application-key nil {})
    (let [resp (handler (oppija-request :get (str "/hakemus/api/oppija/application/" @oppija-application-key) "oppija-owner"))]
      (should= 200 (:status resp))))

  (it "gets the application by ssn when the session has no person although the application has one"
    (persist-oppija-session! "oppija-owner-without-person" "strong" nil {:ssn {:value "010101A123N" :locked true}})
    (persist-oppija-session! "oppija-other-without-person" "strong" nil {:ssn {:value "020202A0202" :locked true}})
    (should= 200 (:status (handler (oppija-request :get (str "/hakemus/api/oppija/application/" @oppija-application-key)
                                                   "oppija-owner-without-person"))))
    (should= 404 (:status (handler (oppija-request :get (str "/hakemus/api/oppija/application/" @oppija-application-key)
                                                   "oppija-other-without-person")))))

  (it "does not fall back to the ssn when the session has a different person"
    (persist-oppija-session! "oppija-other-person-same-ssn" "strong" "1.2.3.4.5.77" {:ssn {:value "010101A123N" :locked true}})
    (should= 404 (:status (handler (oppija-request :get (str "/hakemus/api/oppija/application/" @oppija-application-key)
                                                   "oppija-other-person-same-ssn")))))

  (it "gets the application by eidas id when the session has no person although the application has one"
    (set-application-owner! @oppija-application-key "1.2.3.4.5.6" {:session {:data {:auth-type "eidas" :eidas-id "FI/SE/eidas-1"}}})
    (persist-oppija-session! "oppija-eidas-without-person" "eidas" nil {} "FI/SE/eidas-1")
    (persist-oppija-session! "oppija-eidas-other-without-person" "eidas" nil {} "FI/SE/eidas-2")
    (should= 200 (:status (handler (oppija-request :get (str "/hakemus/api/oppija/application/" @oppija-application-key)
                                                   "oppija-eidas-without-person"))))
    (should= 404 (:status (handler (oppija-request :get (str "/hakemus/api/oppija/application/" @oppija-application-key)
                                                   "oppija-eidas-other-without-person")))))

  (it "does not open the application with the session when authenticated applying is turned off"
    (with-redefs [fc/feature-enabled? (constantly false)]
      (should= 404 (:status (handler (oppija-request :get (str "/hakemus/api/oppija/application/" @oppija-application-key) "oppija-owner"))))
      (should= 404 (:status (handler (oppija-request :get (str "/hakemus/auth/application/" @oppija-application-key) "oppija-owner"))))))

  (it "does not accept the session in another browser"
    (should= 401 (:status (handler (oppija-request :get (str "/hakemus/api/oppija/application/" @oppija-application-key)
                                                   "oppija-owner" nil "other-browser")))))

  (it "stores only a hash of the session key"
    (let [stored-keys (jdbc/with-db-transaction [conn {:datasource (ataru-db/get-datasource :db)}]
                        (set (map :key (jdbc/query conn ["SELECT key FROM oppija_sessions"]))))]
      (should-not (contains? stored-keys "oppija-owner"))
      (should (contains? stored-keys (oss/key-hash "oppija-owner")))))

  (it "accepts a session stored before key hashing without a user agent during the transition"
    (let [legacy-key "0f8e7d6c-5b4a-4321-9876-abcdef012345"]
      (ataru-db/exec :db oss/yesql-add-oppija-session-query! {:key    legacy-key
                                                              :ticket "ST-legacy"
                                                              :data   {:auth-type  "strong"
                                                                       :person-oid "1.2.3.4.5.6"
                                                                       :fields     {}}})
      (try
        (should= 200 (:status (handler (oppija-request :get (str "/hakemus/api/oppija/application/" @oppija-application-key)
                                                       legacy-key nil "any-browser"))))
        (finally
          (oss/delete-session-by-key! legacy-key)))))

  (it "does not accept the stored hash of a session key as a session key"
    (should= 401 (:status (handler (oppija-request :get (str "/hakemus/api/oppija/application/" @oppija-application-key)
                                                   (oss/key-hash "oppija-owner"))))))

  (it "does not get the application of another person"
    (let [resp (handler (oppija-request :get (str "/hakemus/api/oppija/application/" @oppija-application-key) "oppija-other"))]
      (should= 404 (:status resp))))

  (it "does not get the application with weak authentication"
    (let [resp (handler (oppija-request :get (str "/hakemus/api/oppija/application/" @oppija-application-key) "oppija-weak"))]
      (should= 404 (:status resp))))

  (it "does not edit the application of another person"
    (let [resp (handler (oppija-request :put "/hakemus/api/oppija/application" "oppija-other"
                                        (oppija-edit-body)))]
      (should= 404 (:status resp))))

  (it "edits the application, refreshes the locked fields from the session and stores the authentication of the version"
    (reset! audit-entries [])
    (let [resp (parse-body (handler (oppija-request :put "/hakemus/api/oppija/application" "oppija-owner"
                                                    (oppija-edit-body))))
          application (get-application-by-id (-> resp :body :id))]
      (should= 200 (:status resp))
      (should= @oppija-application-key (:key application))
      (should= "edited@foo.com" (get-answer application "email"))
      (should= "Aku Petteri Vtj" (get-answer application "first-name"))
      (should (some #(= "1.2.3.4.5.6" (get-in % [:user :oid])) @audit-entries))
      (should= "strong" (get-in (latest-tunnistautuminen @oppija-application-key) [:session :data :auth-type]))
      (should-not (contains? (get-in (latest-tunnistautuminen @oppija-application-key) [:session :data]) :user-agent))))

  (it "refreshes a field hidden from the applicant from the session"
    (persist-oppija-session! "oppija-owner-new-ssn" "strong" "1.2.3.4.5.6"
                             {:ssn        {:value "020202A0202" :locked true}
                              :first-name {:value (->> (store/get-latest-application-by-key @oppija-application-key)
                                                       :answers
                                                       (filter #(= "first-name" (:key %)))
                                                       first
                                                       :value)
                                           :locked true}})
    (let [resp        (parse-body (handler (oppija-request :put "/hakemus/api/oppija/application" "oppija-owner-new-ssn"
                                                           (oppija-edit-body))))
          application (get-application-by-id (-> resp :body :id))]
      (should= 200 (:status resp))
      (should= "020202A0202" (get-answer application "ssn"))))

  (it "does not edit the application without a session"
    (let [resp (parse-body (handler (oppija-request :put "/hakemus/api/oppija/application" nil
                                                    (oppija-edit-body))))]
      (should= 401 (:status resp))
      (should= "oppija-edit-session-not-found" (get-in resp [:body :code]))))

  (it "does not edit the application with the session when authenticated applying is turned off"
    (with-redefs [fc/feature-enabled? (constantly false)]
      (should= 404 (:status (handler (oppija-request :put "/hakemus/api/oppija/application" "oppija-owner"
                                                     (oppija-edit-body)))))))

  (it "does not edit the application with weak authentication"
    (should= 404 (:status (handler (oppija-request :put "/hakemus/api/oppija/application" "oppija-weak"
                                                   (oppija-edit-body))))))

  (it "does not save changes to an inactivated application"
    (let [set-state! (fn [state]
                       (jdbc/with-db-transaction [conn {:datasource (ataru-db/get-datasource :db)}]
                         (jdbc/execute! conn ["UPDATE application_reviews SET state = ? WHERE application_key = ?"
                                              state @oppija-application-key])))
          latest-id  (:id (store/get-latest-application-by-key @oppija-application-key))]
      (set-state! "inactivated")
      (try
        (let [resp (parse-body (handler (oppija-request :put "/hakemus/api/oppija/application" "oppija-owner"
                                                        (oppija-edit-body))))]
          (should= 400 (:status resp))
          (should= "inactivated" (get-in resp [:body :code]))
          (should= latest-id (:id (store/get-latest-application-by-key @oppija-application-key))))
        (finally
          (set-state! "unprocessed")))))

  (it "does not save changes made to an application version that is no longer the latest"
    (let [latest-id (:id (store/get-latest-application-by-key @oppija-application-key))
          stale     (parse-body (handler (oppija-request :put "/hakemus/api/oppija/application" "oppija-owner"
                                                         (assoc (oppija-edit-body) :id (dec latest-id)))))]
      (should= 400 (:status stale))
      (should= "application-modified-after-opening" (get-in stale [:body :code]))
      (should= latest-id (:id (store/get-latest-application-by-key @oppija-application-key)))
      (should= 200 (:status (handler (oppija-request :put "/hakemus/api/oppija/application" "oppija-owner"
                                                     (assoc (oppija-edit-body) :id latest-id)))))))

  (it "rejects the later of two simultaneous saves as a stale save"
    (let [latest-id (:id (store/get-latest-application-by-key @oppija-application-key))
          resp      (with-redefs [store/update-application
                                  (fn [& _]
                                    (throw (ex-info "Application has been modified after it was opened"
                                                    {:cause :application-modified-after-opening})))]
                      (parse-body (handler (oppija-request :put "/hakemus/api/oppija/application" "oppija-owner"
                                                           (assoc (oppija-edit-body) :id latest-id)))))]
      (should= 400 (:status resp))
      (should= "application-modified-after-opening" (get-in resp [:body :code]))
      (should= latest-id (:id (store/get-latest-application-by-key @oppija-application-key)))))

  (it "logs a denied access to the application of another person"
    (reset! audit-entries [])
    (handler (oppija-request :get (str "/hakemus/api/oppija/application/" @oppija-application-key) "oppija-other"))
    (should (some #(and (= "1.2.3.4.5.7" (get-in % [:user :oid]))
                        (= @oppija-application-key (get-in % [:target :applicationOid])))
                  (test-utils/audit-entries-for audit-entries "epäonnistunut"))))

  (it "responds service unavailable when the owner of the application cannot be checked"
    (with-redefs [application-service/application-belongs-to-oppija? (fn [& _] (throw (ex-info "ONR down" {})))]
      (should= 503 (:status (handler (oppija-request :get (str "/hakemus/api/oppija/application/" @oppija-application-key) "oppija-owner"))))
      (should= 503 (:status (handler (oppija-request :put "/hakemus/api/oppija/application" "oppija-owner"
                                                     (oppija-edit-body)))))))

  (it "deletes the session by the hash of the session key on logout"
    (persist-oppija-session! "oppija-logout" "strong" "1.2.3.4.5.6")
    (let [resp (handler (oppija-request :get "/hakemus/auth/oppija/logout" "oppija-logout"))]
      (should= 302 (:status resp))
      (should-not (:logged-in (oss/read-session "oppija-logout" "oppija-browser")))))

  (it "does not refresh the fields from the session when the application was not submitted authenticated"
    (set-application-owner! @oppija-application-key "1.2.3.4.5.6" {})
    (persist-oppija-session! "oppija-owner-renamed" "strong" "1.2.3.4.5.6"
                             {:ssn        {:value "010101A123N" :locked true}
                              :first-name {:value "Toinen Nimi" :locked true}})
    (let [first-name  (->> (store/get-latest-application-by-key @oppija-application-key)
                           :answers
                           (filter #(= "first-name" (:key %)))
                           first
                           :value)
          body        (-> (oppija-edit-body)
                          (update :answers (partial mapv #(cond-> %
                                                            (= "first-name" (:key %))
                                                            (assoc :value first-name)))))
          resp        (parse-body (handler (oppija-request :put "/hakemus/api/oppija/application" "oppija-owner-renamed" body)))
          application (get-application-by-id (-> resp :body :id))]
      (should= 200 (:status resp))
      (should= first-name (get-answer application "first-name"))))

  (it "redirects to oppija login when opening the application without a session"
    (let [resp (handler (oppija-request :get (str "/hakemus/auth/application/" @oppija-application-key) nil))]
      (should= 302 (:status resp))
      (should (str/includes? (get-in resp [:headers "Location"])
                                        (str "/hakemus/auth/oppija?lang=fi&target=")))
      (should (str/ends-with? (get-in resp [:headers "Location"])
                                         (str "/hakemus/auth/application/" @oppija-application-key)))))

  (it "renders the application page with a session"
    (let [resp (handler (oppija-request :get (str "/hakemus/auth/application/" @oppija-application-key) "oppija-owner"))]
      (should= 200 (:status resp))))

  (it "gets the application by the eIDAS id of the first version when the application has no person yet"
    (set-application-owner! @oppija-application-key nil {:session {:data {:auth-type "eidas" :eidas-id "FI/SE/eidas-1"}}})
    (persist-oppija-session! "oppija-eidas" "eidas" "1.2.3.4.5.99" {} "FI/SE/eidas-1")
    (persist-oppija-session! "oppija-eidas-other" "eidas" "1.2.3.4.5.98" {} "FI/SE/eidas-2")
    (should= 200 (:status (handler (oppija-request :get (str "/hakemus/api/oppija/application/" @oppija-application-key) "oppija-eidas"))))
    (should= 404 (:status (handler (oppija-request :get (str "/hakemus/api/oppija/application/" @oppija-application-key) "oppija-eidas-other")))))

  (it "returns a signed download url for an attachment of the application with the session"
    (reset! audit-entries [])
    (with-redefs [store/get-latest-application-by-key-for-edit (constantly {:answers [{:key       "liite"
                                                                                       :fieldType "attachment"
                                                                                       :value     ["attachment-1"]}]})
                  file-store/get-metadata                      (fn [_ keys]
                                                                 [{:key                 (first keys)
                                                                   :content-type        "application/pdf"
                                                                   :content-disposition "attachment; filename=\"liite.pdf\""
                                                                   :virus-scan-status   "done"
                                                                   :deleted             nil}])
                  temp-file-store/signed-download-url          (fn [_ key content-type content-disposition]
                                                                 (str "https://s3.example/" key "?type=" content-type
                                                                      "&disposition=" content-disposition))]
      (let [resp (parse-body (handler (oppija-request :get (str "/hakemus/api/files/attachment-1/signed-download?application-key="
                                                                @oppija-application-key)
                                                      "oppija-owner")))]
        (should= 200 (:status resp))
        (should= "https://s3.example/attachment-1?type=application/pdf&disposition=attachment; filename=\"liite.pdf\""
                 (get-in resp [:body :url]))
        (should (some #(and (= "1.2.3.4.5.6" (get-in % [:user :oid]))
                            (= @oppija-application-key (get-in % [:target :applicationOid]))
                            (str/includes? (pr-str (:changes %)) "attachment-1"))
                      (test-utils/audit-entries-for audit-entries "luku"))))))

  (it "does not return a signed download url for an attachment that is not in the latest version of the application"
    (with-redefs [store/get-latest-application-by-key-for-edit (constantly {:answers [{:key       "liite"
                                                                                       :fieldType "attachment"
                                                                                       :value     ["attachment-1"]}]})
                  file-store/get-metadata                      (fn [& _] (throw (ex-info "should not be called" {})))]
      (should= 404 (:status (handler (oppija-request :get (str "/hakemus/api/files/attachment-2/signed-download?application-key="
                                                               @oppija-application-key)
                                                     "oppija-owner"))))))

  (it "does not return a signed download url for an attachment that is not scanned clean or is deleted"
    (doseq [metadata [{:virus-scan-status "not_started" :deleted nil}
                      {:virus-scan-status "virus_found" :deleted nil}
                      {:virus-scan-status "done" :deleted "2026-01-01T00:00:00Z"}]]
      (with-redefs [store/get-latest-application-by-key-for-edit (constantly {:answers [{:key       "liite"
                                                                                         :fieldType "attachment"
                                                                                         :value     ["attachment-1"]}]})
                    file-store/get-metadata                      (fn [_ keys] [(assoc metadata :key (first keys))])]
        (should= 404 (:status (handler (oppija-request :get (str "/hakemus/api/files/attachment-1/signed-download?application-key="
                                                                 @oppija-application-key)
                                                       "oppija-owner")))))))

  (it "does not return a signed download url to another person, a weak session or without a session"
    (with-redefs [store/get-latest-application-by-key-for-edit (constantly {:answers [{:key       "liite"
                                                                                       :fieldType "attachment"
                                                                                       :value     ["attachment-1"]}]})
                  file-store/get-metadata                      (fn [& _] (throw (ex-info "should not be called" {})))]
      (let [url (str "/hakemus/api/files/attachment-1/signed-download?application-key=" @oppija-application-key)]
        (should= 404 (:status (handler (oppija-request :get url "oppija-other"))))
        (should= 404 (:status (handler (oppija-request :get url "oppija-weak"))))
        (should= 401 (:status (handler (oppija-request :get url nil)))))))

  (it "responds service unavailable when the attachment metadata cannot be fetched"
    (with-redefs [store/get-latest-application-by-key-for-edit (constantly {:answers [{:key       "liite"
                                                                                       :fieldType "attachment"
                                                                                       :value     ["attachment-1"]}]})
                  file-store/get-metadata                      (fn [& _] (throw (RuntimeException. "Liiteri down")))]
      (should= 503 (:status (handler (oppija-request :get (str "/hakemus/api/files/attachment-1/signed-download?application-key="
                                                               @oppija-application-key)
                                                     "oppija-owner"))))))

  (it "does not return a signed download url when authenticated applying is turned off"
    (with-redefs [fc/feature-enabled? (constantly false)]
      (should= 404 (:status (handler (oppija-request :get (str "/hakemus/api/files/attachment-1/signed-download?application-key="
                                                               @oppija-application-key)
                                                     "oppija-owner"))))))

  (it "does not serve attachments by the old download route"
    (should= 404 (:status (handler (oppija-request :get (str "/hakemus/api/files/attachment-1?application-key=" @oppija-application-key)
                                                   "oppija-owner")))))

  (it "does not delete attachments by the old delete route"
    (let [deleted-keys (atom [])]
      (with-redefs [file-store/delete-file (fn [_ key] (swap! deleted-keys conj key) {:key key})]
        (should= 404 (:status (handler (oppija-request :delete "/hakemus/api/files/attachment-1" nil))))
        (should= 404 (:status (handler (oppija-request :delete "/hakemus/api/files/attachment-1" "oppija-owner"))))
        (should= [] @deleted-keys)))))


(defn- cookie-value [resp cookie-name]
  (some->> (get-in resp [:headers "Set-Cookie"])
           (some #(re-find (re-pattern (str "^" cookie-name "=([^;]*)")) %))
           second))

(defn- virkailija-request [method path {:keys [binding session user-agent body]}]
  (let [cookies (cond-> []
                  binding (conj (str "virkailija-binding-" (subs (handoff/binding-hash binding) 0 12) "=" binding))
                  session (conj (str "virkailija-session=" session)))]
    (cond-> (mock/request method path (some-> body json/generate-string))
      true             (mock/content-type "application/json")
      true             (mock/header "user-agent" (or user-agent "test-browser"))
      (seq cookies)    (mock/header "cookie" (str/join "; " cookies)))))

(defn- application-events [application-key]
  (jdbc/with-db-transaction [conn {:datasource (ataru-db/get-datasource :db)}]
    (jdbc/query conn ["SELECT event_type, virkailija_oid, virkailija_organizations FROM application_events
                       WHERE application_key = ? ORDER BY id" application-key])))

(def ^:private virkailija-application-key (atom nil))

(defn- with-virkailija-session-edit-enabled [f]
  (let [feature-enabled? fc/feature-enabled?]
    (with-redefs [fc/feature-enabled? (fn [feature] (or (= :virkailija-session-edit feature)
                                                        (feature-enabled? feature)))]
      (f))))

(defn- hakija-session-for!
  "Hakemuspalvelun istunto virkailijan istunnolle, oletuksena virkailijan testihakemuksen muokkaukseen."
  [virkailija-session-key & [{:keys [purpose target identity]
                              :or   {purpose "modify"}}]]
  (handoff-spec/save-virkailija-session! virkailija-session-key
                                         {:identity (merge {:oid                      "1.2.246.562.24.00000001213"
                                                            :ticket                   "ST-1"
                                                            :user-right-organizations {:edit-applications [{:oid "1.2.246.562.10.1"}]}}
                                                           identity)})
  (handoff/create-hakija-session! (handoff/read-virkailija-session virkailija-session-key)
                                  "test-browser"
                                  purpose
                                  (or target @virkailija-application-key)))

(defn- virkailija-edit-body
  "Muokattu hakemus virkailijan istunnolla tallennettavaksi; testiaineiston kiinteä :id jätetään pois."
  []
  (dissoc application-edited-email :id))

(describe "virkailija session handoff routes"
  (tags :unit :hakija-routes)

  (around [spec]
    (with-oppija-route-redefs (with-virkailija-session-edit-enabled spec)))

  (before-all
    (ataru-db/exec :db handoff-spec/yesql-upsert-virkailija<! {:oid        "1.2.246.562.24.00000001213"
                                                                :first_name "Hemuli"
                                                                :last_name  "Hemuli?"})
    (reset! form (db/init-db-fixture form-fixtures/person-info-form))
    (with-oppija-route-redefs
      (let [resp (-> (mock/request :post "/hakemus/api/application"
                                   (json/generate-string application-fixtures/person-info-form-application))
                     (mock/content-type "application/json")
                     handler
                     parse-body)]
        (reset! virkailija-application-key (:key (get-application-by-id (-> resp :body :id)))))))

  (it "sets a binding cookie and redirects to the virkailija application with its hash"
    (let [resp           (handler (virkailija-request :get "/hakemus/auth/virkailija/start?purpose=modify&target=key-1" {}))
          binding        (cookie-value resp "virkailija-binding-[0-9a-f]{12}")]
      (should= 302 (:status resp))
      (should (some? binding))
      (should (str/includes? (get-in resp [:headers "Location"])
                             (str "lomake-editori/virkailija-handoff?")))
      (should (str/includes? (get-in resp [:headers "Location"])
                             (str "binding-hash=" (handoff/binding-hash binding))))))

  (it "exchanges the token for a session only in the browser that has the binding cookie"
    (handoff-spec/save-virkailija-session! "virkailija-session-1" {})
    (let [binding (handoff/new-binding-value)
          token   (handoff/create-handoff-token! {:key "virkailija-session-1" :identity {:oid "1.2.246.562.24.00000001213"}}
                                                 "modify" @virkailija-application-key (handoff/binding-hash binding))
          resp    (handler (virkailija-request :get (str "/hakemus/auth/virkailija?token=" token) {:binding binding}))]
      (should= 302 (:status resp))
      (should= (str "/hakemus/virkailija/application/" @virkailija-application-key)
               (get-in resp [:headers "Location"]))
      (should (some? (handoff/virkailija-session-for-hakija-session (cookie-value resp "virkailija-session")
                                                                    "test-browser" ["modify"] @virkailija-application-key)))
      (let [session-cookie (some #(when (str/starts-with? % "virkailija-session=") %) (get-in resp [:headers "Set-Cookie"]))]
        (should (str/includes? session-cookie (str "Path=/hakemus/api/virkailija/application/" @virkailija-application-key)))
        (should (str/includes? session-cookie "SameSite=Strict"))
        (should (str/includes? session-cookie "HttpOnly")))))

  (it "stores only a hash of the session key and accepts the session only for its purpose, target and browser"
    (let [session-key (hakija-session-for! "virkailija-session-9")
          stored-keys (jdbc/with-db-transaction [conn {:datasource (ataru-db/get-datasource :db)}]
                        (set (map :key_hash (jdbc/query conn ["SELECT key_hash FROM hakija_virkailija_sessions"]))))]
      (should-not (contains? stored-keys session-key))
      (should (contains? stored-keys (handoff/binding-hash session-key)))
      (should (some? (handoff/virkailija-session-for-hakija-session session-key "test-browser" ["modify"] @virkailija-application-key)))
      (should-be-nil (handoff/virkailija-session-for-hakija-session session-key "other-browser" ["modify"] @virkailija-application-key))
      (should-be-nil (handoff/virkailija-session-for-hakija-session session-key "test-browser" ["rewrite"] @virkailija-application-key))
      (should-be-nil (handoff/virkailija-session-for-hakija-session session-key "test-browser" ["modify"] "1.2.246.562.11.00000000000000000001"))
      (with-redefs [handoff/authorized? (constantly true)]
        (should= 401 (:status (handler (virkailija-request :get "/hakemus/api/virkailija/application/1.2.246.562.11.00000000000000000001"
                                                           {:session session-key}))))
        (should= 401 (:status (handler (virkailija-request :get (str "/hakemus/api/virkailija/application/" @virkailija-application-key "?rewrite=true")
                                                           {:session session-key}))))
        (should= 401 (:status (handler (virkailija-request :get (str "/hakemus/api/virkailija/application/" @virkailija-application-key)
                                                           {:session session-key :user-agent "other-browser"})))))))

  (it "rejects the token without the binding cookie and does not accept it again"
    (handoff-spec/save-virkailija-session! "virkailija-session-2" {})
    (let [binding (handoff/new-binding-value)
          token   (handoff/create-handoff-token! {:key "virkailija-session-2" :identity {:oid "1.2.246.562.24.00000001213"}}
                                                 "modify" @virkailija-application-key (handoff/binding-hash binding))]
      (should= 403 (:status (handler (virkailija-request :get (str "/hakemus/auth/virkailija?token=" token)
                                                         {:binding (handoff/new-binding-value)}))))
      (should= 403 (:status (handler (virkailija-request :get (str "/hakemus/auth/virkailija?token=" token)
                                                         {:binding binding}))))))

  (it "rejects the token in another browser than the one of the virkailija session"
    (handoff-spec/save-virkailija-session! "virkailija-session-3" {})
    (let [binding (handoff/new-binding-value)
          token   (handoff/create-handoff-token! {:key "virkailija-session-3" :identity {:oid "1.2.246.562.24.00000001213"}}
                                                 "modify" @virkailija-application-key (handoff/binding-hash binding))]
      (should= 403 (:status (handler (virkailija-request :get (str "/hakemus/auth/virkailija?token=" token)
                                                         {:binding binding :user-agent "other-browser"}))))))

  (it "rejects the token when neither the request nor the virkailija session has a browser"
    (handoff-spec/save-virkailija-session! "virkailija-session-no-browser" {:user-agent nil})
    (let [binding (handoff/new-binding-value)
          token   (handoff/create-handoff-token! {:key "virkailija-session-no-browser" :identity {:oid "1.2.246.562.24.00000001213"}}
                                                 "modify" @virkailija-application-key (handoff/binding-hash binding))]
      (should= 403 (:status (handler (update (virkailija-request :get (str "/hakemus/auth/virkailija?token=" token)
                                                                 {:binding binding})
                                             :headers dissoc "user-agent"))))))

  (it "gets the application with the session when the virkailija has the right to edit it"
    (let [session-key (hakija-session-for! "virkailija-session-4")]
      (reset! audit-entries [])
      (with-redefs [handoff/authorized? (constantly true)]
        (let [resp (parse-body (handler (virkailija-request :get (str "/hakemus/api/virkailija/application/" @virkailija-application-key)
                                                            {:session session-key})))]
          (should= 200 (:status resp))
          (should= @virkailija-application-key (get-in resp [:body :application :key]))
          (should (some #(= "1.2.246.562.24.00000001213" (get-in % [:user :oid])) @audit-entries))))
      (with-redefs [handoff/authorized? (constantly false)]
        (should= 403 (:status (handler (virkailija-request :get (str "/hakemus/api/virkailija/application/" @virkailija-application-key)
                                                           {:session session-key})))))))

  (it "rejects the session after the virkailija has logged out"
    (let [session-key (hakija-session-for! "virkailija-session-5")]
      (handoff-spec/save-virkailija-session! "virkailija-session-5" {:logged-in false})
      (with-redefs [handoff/authorized? (constantly true)]
        (should= 401 (:status (handler (virkailija-request :get (str "/hakemus/api/virkailija/application/" @virkailija-application-key)
                                                           {:session session-key})))))))

  (it "rejects the session when the virkailija session handoff is turned off"
    (let [session-key (hakija-session-for! "virkailija-session-8")]
      (with-redefs [handoff/authorized?    (constantly true)
                    fc/feature-enabled?    (constantly false)]
        (should= 401 (:status (handler (virkailija-request :get (str "/hakemus/api/virkailija/application/" @virkailija-application-key)
                                                           {:session session-key})))))))

  (it "edits the application with the session and records the virkailija and organizations in the event"
    (let [session-key (hakija-session-for! "virkailija-session-6")]
      (with-redefs [handoff/authorized? (constantly true)]
        (let [resp (parse-body (handler (virkailija-request :put (str "/hakemus/api/virkailija/application/" @virkailija-application-key)
                                                            {:session session-key
                                                             :body    (virkailija-edit-body)})))]
          (should= 200 (:status resp))
          (should= "edited@foo.com" (get-answer (get-application-by-id (-> resp :body :id)) "email"))
          (should= {:event_type               "updated-by-virkailija"
                    :virkailija_oid           "1.2.246.562.24.00000001213"
                    :virkailija_organizations ["1.2.246.562.10.1"]}
                   (last (application-events @virkailija-application-key)))))))

  (it "creates an application with the session"
    (reset! audit-entries [])
    (let [form-key    (:key (form-store/fetch-by-id (:form application-fixtures/person-info-form-application)))
          session-key (hakija-session-for! "virkailija-session-7" {:purpose "create-form" :target form-key})
          resp        (parse-body (handler (virkailija-request :post (str "/hakemus/api/virkailija/form/" form-key "/application")
                                                               {:session session-key
                                                                :body    application-fixtures/person-info-form-application})))
          key         (:key (get-application-by-id (-> resp :body :id)))]
      (should= 200 (:status resp))
      (should= "received-from-virkailija" (:event_type (first (application-events key))))
      (should (some #(and (= "lisäys" (:operation %))
                          (= "1.2.246.562.24.00000001213" (get-in % [:user :oid])))
                    @audit-entries))
      (should= "1.2.246.562.24.00000001213" (:virkailija_oid (first (application-events key))))))

  (it "does not create an application to another form than the one of the session"
    (let [session-key (hakija-session-for! "virkailija-session-10" {:purpose "create-form" :target "other-form-key"})]
      (should= 401 (:status (handler (virkailija-request :post "/hakemus/api/virkailija/form/form-key/application"
                                                         {:session session-key
                                                          :body    application-fixtures/person-info-form-application}))))
      (should= 403 (:status (handler (virkailija-request :post "/hakemus/api/virkailija/form/other-form-key/application"
                                                         {:session session-key
                                                          :body    application-fixtures/person-info-form-application}))))))

  (it "checks the right of the virkailija to edit the application in each request"
    (let [superuser-session (hakija-session-for! "virkailija-session-11" {:identity {:superuser true}})
          other-session     (hakija-session-for! "virkailija-session-12" {:identity {:user-right-organizations {:edit-applications [{:oid "1.2.246.562.10.999"}]}}})]
      (should= 200 (:status (handler (virkailija-request :get (str "/hakemus/api/virkailija/application/" @virkailija-application-key)
                                                         {:session superuser-session}))))
      (should= 403 (:status (handler (virkailija-request :get (str "/hakemus/api/virkailija/application/" @virkailija-application-key)
                                                         {:session other-session}))))
      (should= 403 (:status (handler (virkailija-request :put (str "/hakemus/api/virkailija/application/" @virkailija-application-key)
                                                         {:session other-session
                                                          :body    (virkailija-edit-body)}))))))

  (it "rewrites the application only with a session handed off for rewriting and without the person"
    (let [rewrite-session (hakija-session-for! "virkailija-session-13" {:purpose "rewrite" :identity {:superuser true}})
          resp            (parse-body (handler (virkailija-request :put (str "/hakemus/api/virkailija/application/" @virkailija-application-key "?rewrite=true")
                                                                   {:session rewrite-session
                                                                    :body    (virkailija-edit-body)})))]
      (should= 200 (:status resp))
      (should-be-nil (:person-oid (get-application-by-id (-> resp :body :id))))
      (should= 401 (:status (handler (virkailija-request :put (str "/hakemus/api/virkailija/application/" @virkailija-application-key)
                                                         {:session rewrite-session
                                                          :body    (virkailija-edit-body)}))))))

  (it "does not save changes made to an application version that is no longer the latest"
    (let [session-key (hakija-session-for! "virkailija-session-14")
          latest-id   (:id (store/get-latest-application-by-key @virkailija-application-key))]
      (with-redefs [handoff/authorized? (constantly true)]
        (let [resp (parse-body (handler (virkailija-request :put (str "/hakemus/api/virkailija/application/" @virkailija-application-key)
                                                            {:session session-key
                                                             :body    (assoc (virkailija-edit-body) :id (dec latest-id))})))]
          (should= 400 (:status resp))
          (should= "application-modified-after-opening" (get-in resp [:body :code]))
          (should= latest-id (:id (store/get-latest-application-by-key @virkailija-application-key)))))))

  (it "responds not found when the application of the session does not exist"
    (let [missing-key "1.2.246.562.11.00000000000000999999"
          session-key (hakija-session-for! "virkailija-session-15" {:target missing-key})]
      (with-redefs [handoff/authorized? (constantly true)]
        (should= 404 (:status (handler (virkailija-request :put (str "/hakemus/api/virkailija/application/" missing-key)
                                                           {:session session-key
                                                            :body    (virkailija-edit-body)})))))))

  (it "logs a failed handoff in the name of the virkailija of the token"
    (handoff-spec/save-virkailija-session! "virkailija-session-16" {})
    (reset! audit-entries [])
    (let [binding (handoff/new-binding-value)
          token   (handoff/create-handoff-token! {:key "virkailija-session-16" :identity {:oid "1.2.246.562.24.00000001213"}}
                                                 "modify" @virkailija-application-key (handoff/binding-hash binding))]
      (handler (virkailija-request :get (str "/hakemus/auth/virkailija?token=" token)
                                   {:binding binding :user-agent "other-browser"}))
      (should (some #(= "1.2.246.562.24.00000001213" (get-in % [:user :oid]))
                    (test-utils/audit-entries-for audit-entries "epäonnistunut"))))))
