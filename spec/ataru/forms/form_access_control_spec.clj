(ns ataru.forms.form-access-control-spec
  (:require
    [speclj.core :refer [describe it should= should-not should-not-be-nil tags]]
    [ataru.organization-service.organization-service :as os]
    [ataru.forms.form-access-control :as fac]
    [ataru.forms.form-store :as form-store]
    [ataru.fixtures.form :as form-fixtures]
    [ataru.component-data.kk-application-payment-module :as payment-module :refer [kk-application-payment-wrapper-key]]
    [ataru.component-data.person-info-module :refer [person-info-module
                                                     payment-module-nationality-visibility-conditions]]
    [ataru.util :as util]
    [ataru.tarjonta-service.mock-tarjonta-service :as mts]
    [ataru.tarjonta-service.tarjonta-protocol :as tarjonta-protocol]
    [ataru.time :as time]))

(defonce session
  {:identity
   {:user-right-organizations {:form-edit [{:oid "1.2.246.562.10.1234334543"}
                                           {:oid "form-access-control-test-oppilaitos"}]}}})

(def basic-form
  {:key              "form-access-control-test-basic-form"
   :organization-oid "1.2.246.562.10.1234334543"})

(def form-with-hakukohde
  {:key              "form-access-control-test-hakukohde-form"
   :organization-oid "no-access-to-this-org"})

(def yhteishaku-form
  {:key              "form-access-control-test-yhteishaku-form"
   :organization-oid "no-access-to-this-org"})

(def field-id-test-form
  {:key              "test-field-id-change-form"
   :organization-oid "1.2.246.562.10.12345"
   :created_by       "Test-user"
   :content          [{:fieldClass "formField"
                       :id         "vanha-id"}
                      {:fieldClass "formField"
                       :id         "jo-olemassaoleva-id"}]
   :name             {:fi "Testilomake"}
   :locked           nil
   :locked-by        nil})

(def locked-form
  {:key              "form-access-control-test-basic-form"
   :organization-oid "1.2.246.562.10.1234334543"
   :locked           nil
   :locked-by        nil})

(def locked-synthetic-form
  {:key              "form-access-control-test-basic-form"
   :organization-oid "1.2.246.562.10.1234334543"
   :locked           nil
   :locked-by        nil
   :locked-by-oid    "synteettinen_hakemus"})

(describe "update-form-lock"
   (tags :unit)

   (it "changes form lock"
     (with-redefs [form-store/fetch-form (fn [_] locked-form)
                   fac/post-form (fn [form _ _ _ _] form)]
       (let [tarjonta-service     (mts/->MockTarjontaService)
             organization-service (os/->FakeOrganizationService)
             result               (fac/update-form-lock 0 "close" session tarjonta-service organization-service nil)]
         (should-not-be-nil (:locked result)))))

   (it "doesn't allow changing form lock with synthetic forms"
     (with-redefs [form-store/fetch-form (fn [_] locked-synthetic-form)
                   fac/post-form (fn [form _ _ _ _] form)]
       (let [tarjonta-service     (mts/->MockTarjontaService)
             organization-service (os/->FakeOrganizationService)
             result               (try (fac/update-form-lock 0 "close" session tarjonta-service organization-service nil)
                                       (catch Throwable e
                                         (.getMessage e)))]
         (should= "Synteettistä hakemuslomaketta ei voi avata muokattavaksi" result)))))

(describe
  "update-form-payment-info"
  (tags :unit)

  (it "Should not be able to update payment info as a non-superuser"
      (with-redefs [form-store/fetch-by-key (fn [_] field-id-test-form)]
        (let [tarjonta-service (mts/->MockTarjontaService)
              organization-service (os/->FakeOrganizationService)
              non-superuser-session (update session :identity assoc :superuser false)
              result (try (fac/update-form-payment-info "test-field-id-change-form" "payment-type-astu" nil 100
                                                       non-superuser-session tarjonta-service organization-service nil)
                          (catch Throwable e
                            (.getMessage e)))]
          (should= "Vain rekisterinpitäjä voi muokata lomakkeen maksutietoja." result))))

  (it "Should fail to update payment info if form already has applications"
      (with-redefs [form-store/fetch-by-key (fn [_] field-id-test-form)
                    form-store/form-has-applications (fn [form-key]
                                                       (= "test-field-id-change-form" form-key))]
        (let [tarjonta-service (mts/->MockTarjontaService)
              organization-service (os/->FakeOrganizationService)
              superuser-session (update session :identity assoc :superuser true)
              failure-reason (try (fac/update-form-payment-info "test-field-id-change-form" "payment-type-astu" nil 100
                                                                superuser-session tarjonta-service organization-service nil)
                                  (catch Throwable e
                                    (.getMessage e)))]
          (should= "Lomakkeella test-field-id-change-form on hakemuksia." failure-reason)))))

(defn- nationality-field [form]
  (->> (util/flatten-form-fields (:content form))
       (filter #(= "nationality" (some-> (:id %) name)))
       first))

(defn- saved-form-after-post [form]
  (let [saved-form (atom nil)]
    (with-redefs [fac/check-edit-authorization                 (fn [_ _ _ _ do-fn] (do-fn))
                  form-store/create-form-or-increment-version! (fn [form _ _] (reset! saved-form form))]
      (fac/post-form form session (mts/->MockTarjontaService) (os/->FakeOrganizationService) nil))
    @saved-form))

(describe
  "post-form"
  (tags :unit)

  (it "Adds payment module rules to nationality when payment module has been copied to form"
      (let [saved-form (saved-form-after-post (assoc basic-form :content [(person-info-module :onr)
                                                                         (payment-module/kk-application-payment-module)]))]
        (should= "onr" (:id (first (:content saved-form))))
        (should= payment-module-nationality-visibility-conditions
                 (:section-visibility-conditions (nationality-field saved-form)))
        (should-not (contains? (:koodisto-source (nationality-field saved-form)) :default-option))))

  (it "Does not change person info of form without payment module"
      (let [content    [(person-info-module :onr)]
            saved-form (saved-form-after-post (assoc basic-form :content content))]
        (should= content (:content saved-form)))))

(describe
  "upsert-kk-application-payment-module"
  (tags :unit)

  (it "Is not able to upsert application payment module as a non-superuser"
      (with-redefs [form-store/fetch-by-key-for-kk-payment-module-job (fn [_] field-id-test-form)]
        (let [non-superuser-session (update session :identity assoc :superuser false)
              result (try (fac/upsert-kk-application-payment-module "test-field-id-change-form" non-superuser-session nil)
                          (catch Throwable e
                            (.getMessage e)))]
          (should= "Ei oikeuksia muokata lomaketta" result))))

  (it "Updates application payment module"
      (with-redefs [form-store/fetch-by-key-for-kk-payment-module-job (fn [_] form-fixtures/person-info-form)
                    form-store/create-form-or-increment-version! (fn [_ _ _])
                    form-store/form-has-applications (fn [_] false)]
        (let [superuser-session (update session :identity assoc :superuser true)
              result (fac/upsert-kk-application-payment-module "test-field-id-change-form" superuser-session nil)]
          (should= "Lomakkeen maksumoduuli päivitetty" result))))

  (it "Adds application payment module"
      (let [content (filter #(not= (:id %) kk-application-payment-wrapper-key) (:content form-fixtures/person-info-form))
            form (assoc form-fixtures/person-info-form :content content)]
        (with-redefs [form-store/fetch-by-key-for-kk-payment-module-job (fn [_] form)
                      form-store/create-form-or-increment-version! (fn [_ _ _])
                      form-store/form-has-applications (fn [_] false)]
          (let [superuser-session (update session :identity assoc :superuser true)
                result (fac/upsert-kk-application-payment-module "test-field-id-change-form" superuser-session nil)]
            (should= "Lisätty maksumoduuli lomakkeelle" result))))))

(describe
  "form-visible-to-user?"
  (tags :unit)

  (it "is visible when user has edit rights to the form's organization"
    (should= true (fac/form-visible-to-user? basic-form session (mts/->MockTarjontaService) (os/->FakeOrganizationService))))

  (it "is visible when user has edit rights to a tarjoaja of a haku using the form"
    (should= true (fac/form-visible-to-user? form-with-hakukohde session (mts/->MockTarjontaService) (os/->FakeOrganizationService))))

  (it "is not visible through tarjoaja when the haku is toisen asteen yhteishaku"
    (should= false (fac/form-visible-to-user? yhteishaku-form session (mts/->MockTarjontaService) (os/->FakeOrganizationService))))

  (it "is not visible when user has no rights to the form's organization or its hakus"
    (should= false (fac/form-visible-to-user? {:key "form-access-control-test-unknown-form" :organization-oid "no-access-to-this-org"}
                                              session (mts/->MockTarjontaService) (os/->FakeOrganizationService))))

  (it "is not visible when user has no form edit rights at all"
    (should= false (fac/form-visible-to-user? basic-form {:identity {:user-right-organizations {}}}
                                              (mts/->MockTarjontaService) (os/->FakeOrganizationService))))

  (it "is visible to superuser"
    (let [superuser-session (update session :identity assoc :superuser true)]
      (should= true (fac/form-visible-to-user? yhteishaku-form superuser-session (mts/->MockTarjontaService) (os/->FakeOrganizationService))))))

(describe
  "get-forms-for-editor"
  (tags :unit)

  (it "returns form with organization that user has edit rights to"
    (with-redefs [form-store/get-all-forms (fn [_] [basic-form])]
      (let [tarjonta-service     (mts/->MockTarjontaService)
            organization-service (os/->FakeOrganizationService)
            {[form] :forms} (fac/get-forms-for-editor session tarjonta-service organization-service nil false)]
        (should= "form-access-control-test-basic-form" (:key form)))))

  (it "returns regular form with hakukohde that user has edit rights to"
    (with-redefs [form-store/get-all-forms (fn [_] [form-with-hakukohde])]
      (let [tarjonta-service     (mts/->MockTarjontaService)
            organization-service (os/->FakeOrganizationService)
            {[form] :forms}      (fac/get-forms-for-editor session tarjonta-service organization-service nil false)]
        (should= "form-access-control-test-hakukohde-form" (:key form)))))

  (it "does not return toisen asteen yhteishaku form with hakukohde that user has edit rights to"
    (with-redefs [form-store/get-all-forms (fn [_] [yhteishaku-form])]
      (let [tarjonta-service     (mts/->MockTarjontaService)
            organization-service (os/->FakeOrganizationService)
            {forms :forms}       (fac/get-forms-for-editor session tarjonta-service organization-service nil false)]
        (should= 0 (count forms)))))

  (it "returns toisen asteen yhteishaku form to superuser"
    (with-redefs [form-store/get-all-forms (fn [_] [yhteishaku-form])]
      (let [tarjonta-service     (mts/->MockTarjontaService)
            organization-service (os/->FakeOrganizationService)
            superuser-session    (update session :identity assoc :superuser true)
            {forms :forms}       (fac/get-forms-for-editor superuser-session
                                                           tarjonta-service organization-service nil false)]
        (should= 1 (count forms)))))

  (it "does not return closed form"
      (with-redefs [form-store/get-all-forms (fn [_] [(assoc-in yhteishaku-form [:properties :closed] true)])]
        (let [tarjonta-service     (mts/->MockTarjontaService)
              organization-service (os/->FakeOrganizationService)
              superuser-session    (update session :identity assoc :superuser true)
              {forms :forms}       (fac/get-forms-for-editor superuser-session
                                                             tarjonta-service organization-service nil false)]
          (should= true (empty? forms)))))

  (it "returns also closed form"
      (with-redefs [form-store/get-all-forms (fn [_] [(assoc-in yhteishaku-form [:properties :closed] true)])]
        (let [tarjonta-service     (mts/->MockTarjontaService)
              organization-service (os/->FakeOrganizationService)
              superuser-session    (update session :identity assoc :superuser true)
              {forms :forms}       (fac/get-forms-for-editor superuser-session
                                                             tarjonta-service organization-service nil true)]
          (should= 1 (count forms)))))

  (it "Should not be able to update existing form field id as a non-superuser"
      (with-redefs [form-store/fetch-by-key (fn [_] field-id-test-form)]
        (let [tarjonta-service (mts/->MockTarjontaService)
              organization-service (os/->FakeOrganizationService)
              non-superuser-session (update session :identity assoc :superuser false)
              result (try (fac/update-field-id-in-form "test-field-id-change-form" "vanha-id" "uusi-id"
                                                       non-superuser-session tarjonta-service organization-service nil)
                          (catch Throwable e
                            (.getMessage e)))]
          (should= "Ei oikeuksia muokata lomakkeen kentän id:tä." result))))

  (it "Should fail to update existing form field if such field does not exist"
      (with-redefs [form-store/fetch-by-key (fn [_] field-id-test-form)]
        (let [tarjonta-service (mts/->MockTarjontaService)
              organization-service (os/->FakeOrganizationService)
              superuser-session (update session :identity assoc :superuser true)
              failure-reason (try (fac/update-field-id-in-form "test-field-id-change-form" "tuntematon-id" "uusi-id"
                                                               superuser-session tarjonta-service organization-service nil)
                                  (catch Throwable e
                                    (.getMessage e)))]
          (should= "Lomakkeelta ei löytynyt kenttää vanhalla id:llä tuntematon-id" failure-reason))))

  (it "Should fail to update existing form field if field with target id already exists"
      (with-redefs [form-store/fetch-by-key (fn [_] field-id-test-form)]
        (let [tarjonta-service (mts/->MockTarjontaService)
              organization-service (os/->FakeOrganizationService)
              superuser-session (update session :identity assoc :superuser true)
              failure-reason (try (fac/update-field-id-in-form "test-field-id-change-form" "vanha-id" "jo-olemassaoleva-id"
                                                               superuser-session tarjonta-service organization-service nil)
                                  (catch Throwable e
                                    (.getMessage e)))]
          (should= "Lomakkeelta löytyi jo kenttä uudella id:llä jo-olemassaoleva-id" failure-reason))))


  (it "Should fail to update existing form field if form already has applications"
      (with-redefs [form-store/fetch-by-key (fn [_] field-id-test-form)
                    form-store/form-has-applications (fn [form-key]
                                                       (= "test-field-id-change-form" form-key))]
        (let [tarjonta-service (mts/->MockTarjontaService)
              organization-service (os/->FakeOrganizationService)
              superuser-session (update session :identity assoc :superuser true)
              failure-reason (try (fac/update-field-id-in-form "test-field-id-change-form" "vanha" "uusi-id"
                                                               superuser-session tarjonta-service organization-service nil)
                                  (catch Throwable e
                                    (.getMessage e)))]
          (should= "Lomakkeella test-field-id-change-form on hakemuksia." failure-reason)))))

(defn- tarjonta-service-with
  [haut hakukohteet]
  (reify tarjonta-protocol/TarjontaService
    (hakus-by-form-key [_ _] haut)
    (get-hakukohteet [_ _] hakukohteet)))

(defn- hakuaika-starting-in-days
  [days]
  {:start (.plusDays (time/now) days)})

(def haku-started
  {:hakuajat    [(hakuaika-starting-in-days -10)]
   :hakukohteet ["hakukohde-1"]})

(def haku-not-started
  {:hakuajat    [(hakuaika-starting-in-days 10)]
   :hakukohteet ["hakukohde-1"]})

(def tunnistautuminen-test-form
  {:key              "tunnistautuminen-test-form"
   :organization-oid "1.2.246.562.10.1234334543"
   :properties       {:allow-hakeminen-tunnistautuneena false}})

(defn- post-form-with-tunnistautuminen
  "Tallentaa olemassa olevan lomakkeen uuden version id:llä kuten editori, tai uuden lomakkeen
  ilman id:tä, kun aiempaa versiota ei ole."
  [session tarjonta-service previous-version allow?]
  (with-redefs [form-store/fetch-latest-version             (fn [_] (some-> previous-version (assoc :id 1)))
                form-store/latest-id-by-key                 (fn [_] nil)
                form-store/get-organization-oid-by-id       (fn [_] (:organization-oid tunnistautuminen-test-form))
                form-store/create-form-or-increment-version! (fn [form _ _] form)]
    (try
      (fac/post-form (cond-> (assoc-in tunnistautuminen-test-form [:properties :allow-hakeminen-tunnistautuneena] allow?)
                       (some? previous-version) (assoc :id 1))
                     session tarjonta-service (os/->FakeOrganizationService) nil)
      (catch Throwable e
        (.getMessage e)))))

(defn- post-existing-form-with-tunnistautuminen
  [tarjonta-service form]
  (with-redefs [form-store/fetch-latest-version             (fn [_] (assoc tunnistautuminen-test-form :id 1))
                form-store/fetch-by-key                     (fn [_] nil)
                form-store/get-organization-oid-by-id       (fn [_] (:organization-oid tunnistautuminen-test-form))
                form-store/create-form-or-increment-version! (fn [form _ _] form)]
    (try
      (fac/post-form form session tarjonta-service (os/->FakeOrganizationService) nil)
      (catch Throwable e
        (.getMessage e)))))

(def hakuaika-alkanut-error
  "Tunnistautuneena hakeutumisen asetusta ei voi muuttaa hakuajan alettua.")

(describe "hakuaika-alkanut?"
  (tags :unit)

  (it "is false when form is not used in any haku"
    (should= false (fac/hakuaika-alkanut? (tarjonta-service-with [] []) "form-key")))

  (it "is true when hakuaika of haku has started"
    (should= true (fac/hakuaika-alkanut? (tarjonta-service-with [haku-started] []) "form-key")))

  (it "is false when hakuaika of haku has not started"
    (should= false (fac/hakuaika-alkanut? (tarjonta-service-with [haku-not-started] [{:oid "hakukohde-1"}]) "form-key")))

  (it "is true when only hakuaika of hakukohde has started"
    (should= true (fac/hakuaika-alkanut? (tarjonta-service-with [haku-not-started]
                                                                [{:oid      "hakukohde-1"
                                                                  :hakuajat [(hakuaika-starting-in-days -1)]}])
                                         "form-key")))

  (it "is true when hakuaika has already ended"
    (should= true (fac/hakuaika-alkanut? (tarjonta-service-with [{:hakuajat    [{:start (.minusDays (time/now) 20)
                                                                                  :end   (.minusDays (time/now) 10)}]
                                                                   :hakukohteet []}]
                                                                [])
                                         "form-key"))))

(describe "post-form with allow-hakeminen-tunnistautuneena"
  (tags :unit)

  (it "rejects change by non-superuser when hakuaika has started"
    (should= hakuaika-alkanut-error
             (post-form-with-tunnistautuminen session (tarjonta-service-with [haku-started] [])
                                              tunnistautuminen-test-form true)))

  (it "rejects turning setting off by non-superuser when hakuaika has started"
    (should= hakuaika-alkanut-error
             (post-form-with-tunnistautuminen session (tarjonta-service-with [haku-started] [])
                                              (assoc-in tunnistautuminen-test-form [:properties :allow-hakeminen-tunnistautuneena] true)
                                              false)))

  (it "allows change by superuser when hakuaika has started"
    (should= true
             (-> (post-form-with-tunnistautuminen (update session :identity assoc :superuser true)
                                                  (tarjonta-service-with [haku-started] [])
                                                  tunnistautuminen-test-form true)
                 (get-in [:properties :allow-hakeminen-tunnistautuneena]))))

  (it "allows change by non-superuser when hakuaika has not started"
    (should= true
             (-> (post-form-with-tunnistautuminen session (tarjonta-service-with [haku-not-started] [])
                                                  tunnistautuminen-test-form true)
                 (get-in [:properties :allow-hakeminen-tunnistautuneena]))))

  (it "allows change by non-superuser when form is not used in any haku"
    (should= true
             (-> (post-form-with-tunnistautuminen session (tarjonta-service-with [] [])
                                                  tunnistautuminen-test-form true)
                 (get-in [:properties :allow-hakeminen-tunnistautuneena]))))

  (it "allows other changes by non-superuser when hakuaika has started and setting is unchanged"
    (should= false
             (-> (post-form-with-tunnistautuminen session (tarjonta-service-with [haku-started] [])
                                                  tunnistautuminen-test-form false)
                 (get-in [:properties :allow-hakeminen-tunnistautuneena]))))

  (it "allows creating a new form with the setting"
    (should= true
             (-> (post-form-with-tunnistautuminen session (tarjonta-service-with [haku-started] [])
                                                  nil true)
                 (get-in [:properties :allow-hakeminen-tunnistautuneena]))))

  (it "rejects change by non-superuser when form id is given without key"
    (should= hakuaika-alkanut-error
             (post-existing-form-with-tunnistautuminen
              (tarjonta-service-with [haku-started] [])
              (-> tunnistautuminen-test-form
                  (dissoc :key)
                  (assoc :id 1)
                  (assoc-in [:properties :allow-hakeminen-tunnistautuneena] true)))))

  (it "rejects change by non-superuser when form id is given with unknown key"
    (should= hakuaika-alkanut-error
             (post-existing-form-with-tunnistautuminen
              (tarjonta-service-with [haku-started] [])
              (-> tunnistautuminen-test-form
                  (assoc :key "unknown-form-key" :id 1)
                  (assoc-in [:properties :allow-hakeminen-tunnistautuneena] true))))))

(describe "post-form target form"
  (tags :unit)

  (it "rejects a form id that does not exist"
    (with-redefs [form-store/fetch-latest-version             (fn [_] nil)
                  form-store/create-form-or-increment-version! (fn [form _ _] form)]
      (should= "Lomaketta 999999999 ei löytynyt"
               (try
                 (fac/post-form (assoc tunnistautuminen-test-form :id 999999999)
                                session (tarjonta-service-with [] []) (os/->FakeOrganizationService) nil)
                 (catch Throwable e
                   (.getMessage e))))))

  (it "rejects saving a form without id to an existing form key"
    (with-redefs [form-store/latest-id-by-key                 (fn [_] 5)
                  form-store/create-form-or-increment-version! (fn [form _ _] form)]
      (should= "Lomake tunnistautuminen-test-form on jo olemassa"
               (try
                 (fac/post-form tunnistautuminen-test-form
                                session (tarjonta-service-with [] []) (os/->FakeOrganizationService) nil)
                 (catch Throwable e
                   (.getMessage e))))))

  (it "checks edit rights against the form being saved instead of the key in the request"
    (let [tarjonta-service (reify tarjonta-protocol/TarjontaService
                             ;; Käyttäjällä on hakuun perustuva oikeus vain pyynnön avaimen lomakkeeseen.
                             (hakus-by-form-key [_ form-key]
                               (when (= "form-with-rights" form-key)
                                 [{:hakuajat [] :hakukohteet ["hakukohde-1"]}]))
                             (get-hakukohteet [_ oids]
                               (filter #(contains? (set oids) (:oid %))
                                       [{:oid "hakukohde-1" :tarjoaja-oids ["1.2.246.562.10.1234334543"]}])))]
      (with-redefs [form-store/fetch-latest-version             (fn [_] {:id               1
                                                                         :key              "form-without-rights"
                                                                         :organization-oid "no-access-to-this-org"})
                    form-store/get-organization-oid-by-id       (fn [_] "no-access-to-this-org")
                    form-store/create-form-or-increment-version! (fn [form _ _] form)]
        (should= "Käyttäjällä ei oikeutta muokata lomaketta form-without-rights"
                 (try
                   (fac/post-form (assoc tunnistautuminen-test-form :id 1 :key "form-with-rights")
                                  session tarjonta-service (os/->FakeOrganizationService) nil)
                   (catch Throwable e
                     (.getMessage e))))))))

(describe "hakuaika-alkanut-for-editor?"
  (tags :unit)

  (it "requires edit rights to the form"
    (with-redefs [form-store/fetch-by-key                (fn [_] {:id 1 :key "form-without-rights" :organization-oid "no-access-to-this-org"})
                  form-store/get-organization-oid-by-id  (fn [_] "no-access-to-this-org")]
      (should= "Käyttäjällä ei oikeutta muokata lomaketta form-without-rights"
               (try
                 (fac/hakuaika-alkanut-for-editor? "form-without-rights" session
                                                   (tarjonta-service-with [haku-started] []) (os/->FakeOrganizationService))
                 (catch Throwable e
                   (.getMessage e))))))

  (it "tells whether hakuaika has started to a user with edit rights"
    (with-redefs [form-store/fetch-by-key               (fn [_] (assoc tunnistautuminen-test-form :id 1))
                  form-store/get-organization-oid-by-id (fn [_] (:organization-oid tunnistautuminen-test-form))]
      (should= true (fac/hakuaika-alkanut-for-editor? "tunnistautuminen-test-form" session
                                                      (tarjonta-service-with [haku-started] []) (os/->FakeOrganizationService))))))
