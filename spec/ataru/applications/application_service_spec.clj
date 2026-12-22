(ns ataru.applications.application-service-spec
  (:require [ataru.applications.application-service :as application-service]
            [ataru.applications.application-access-control :as aac]
            [ataru.person-service.person-service :as person-service]
            [ataru.applications.application-store :as application-store]
            [ataru.kk-application-payment.fixtures :as payment-fixtures]
            [ataru.kk-application-payment.kk-application-payment :as kk-application-payment]
            [ataru.koodisto.koodisto :as koodisto]
            [speclj.core :refer [describe tags it should== should= should-throw]]
  )
)

(def blank-application {
  :key nil
  :form_id nil
  :person-oid nil
  :sukunimi nil
  :etunimet nil
  :henkilotunnus nil
  :haku nil
  :hakutoiveet nil
  :content nil
  :lang nil
  :state nil
  :submitted nil
  :created nil
  :modified nil
  :application-hakukohde-reviews nil
  :application-hakukohde-attachment-reviews nil
  :application-review-notes nil
})

(defn make-application
  [
    key
    person-oid
  ]
  (assoc blank-application
    :key key
    :person-oid person-oid
  )
)

(defn should-match-application [expected actual]
  (let [
    {
      key :key
      person-oid :person-oid
      sukunimi :sukunimi
      etunimet :etunimet
      henkilotunnus :henkilotunnus
    } expected]
    (should==
      (assoc blank-application
        :key key
        :person-oid person-oid
        :sukunimi sukunimi
        :etunimet etunimet
        :henkilotunnus henkilotunnus
      )
      actual
    )
  )
)

(describe "Services for TUTU"
  (tags :tutu :unit)

  (describe "get-tutu-application"

    (it "returns an application with user data when application is found"
      (let [
        test-app-key "1.2.3"
        test-person-uid "1.2.3.4.5.303"
        service (assoc (application-service/new-application-service) :person-service (person-service/->FakePersonService))
      ] (with-redefs [
          application-store/get-tutu-application (fn [application-key] (make-application application-key test-person-uid))
        ] (should-match-application
            {
              :key test-app-key
              :person-oid test-person-uid
              :sukunimi "Ihminen"
              :etunimet "Testi"
              :henkilotunnus "020202A0202"
            }
            (application-service/get-tutu-application service test-app-key)
          )
        )
      )
    )

    (it "returns nil on when application is not found"
      (let [
        test-app-key "1.2.3"
        service (assoc (application-service/new-application-service) :person-service (person-service/->FakePersonService))
      ] (with-redefs [
          application-store/get-tutu-application (fn [_] nil)
        ] (should=
            nil
            (application-service/get-tutu-application service test-app-key)
          )
        )
      )
    )
  )

  (describe "get-tutu-applications"

    (it "returns a list of applications with user data when applications are found"
      (let [
        test-app-1-key "1.2.3"
        test-app-2-key "1.2.4"
        test-person-1-uid "1.2.3.4.5.303"
        test-person-2-uid "2.2.2"
        service (assoc (application-service/new-application-service) :person-service (person-service/->FakePersonService))
      ] (with-redefs [
          application-store/get-tutu-applications (fn [_] [
            (make-application test-app-1-key test-person-1-uid)
            (make-application test-app-2-key test-person-2-uid)
          ])
        ] (let [results (application-service/get-tutu-applications service [test-app-1-key test-app-2-key])]
            (should-match-application
              {
                :key test-app-1-key
                :person-oid test-person-1-uid
                :sukunimi "Ihminen"
                :etunimet "Testi"
                :henkilotunnus "020202A0202"
              }
              (first results)
            )
            (should-match-application
              {
                :key test-app-2-key
                :person-oid test-person-2-uid
                :sukunimi "Vatanen"
                :etunimet "Ari"
                :henkilotunnus "141196-933S"
              }
              (second results)
            )
          )
        )
      )
    )
  )
)

(describe "Mass update application states"
  (tags :unit)

  (it "returns the actual number of updated application states"
    (let [session {:identity {:oid "1.2.3"}}
          service (application-service/map->CommonApplicationService
                   {:organization-service nil
                    :tarjonta-service     nil
                    :audit-logger         nil})]
      (with-redefs [aac/applications-access-authorized? (constantly true)
                    application-store/mass-update-application-states (fn [passed-session application-keys hakukohde-oids from-state to-state audit-logger]
                                                                       (should= session passed-session)
                                                                       (should= ["application-1" "application-2"] application-keys)
                                                                       (should= ["hakukohde-1"] hakukohde-oids)
                                                                       (should= "unprocessed" from-state)
                                                                       (should= "processing" to-state)
                                                                       (should= nil audit-logger)
                                                                       0)]
        (should=
          0
          (application-service/mass-update-application-states
           service
           session
           ["application-1" "application-2"]
           ["hakukohde-1"]
           "unprocessed"
           "processing"))))))

(describe "Lukuvuosimaksuvelvollisten suodatus kansalaisuuden perusteella"
  (tags :unit)

  (it "käyttää yksilöidylle oppijanumerorekisterin ja muille hakemuksen kansalaisuutta"
    (let [applications [{:id 1 :person-oid "1.2.3.4.5.303"}   ; yksilöity, 784
                        {:id 2 :person-oid "1.2.3.4.5.808"}   ; yksilöity, 250
                        {:id 3 :person-oid "1.2.3.4.5.555"}   ; yksilöity, 756
                        {:id 4 :person-oid "1.2.3.4.5.248"}   ; yksilöity, 248
                        {:id 5 :person-oid "1.2.3.4.5.1"}     ; yksilöimätön
                        {:id 6 :person-oid "1.2.3.4.5.1"}     ; yksilöimätön
                        {:id 7 :person-oid "1.2.3.4.5.1"}     ; yksilöimätön
                        {:id 8}                               ; ei henkilöä
                        {:id 9}]]                             ; ei henkilöä eikä kansalaisuutta, otetaan mukaan
      (with-redefs [koodisto/get-koodisto-options                       (constantly payment-fixtures/koodisto-valtioryhmat-response)
                    application-store/get-nationalities-for-applications (constantly {1 #{"246"}
                                                                                      2 #{"784"}
                                                                                      5 #{"784"}
                                                                                      6 #{"752"}
                                                                                      7 #{"784" "250"}
                                                                                      8 #{"840"}})]
        (should= [1 5 8 9]
                 (map :id (#'application-service/filter-payment-obligated-by-nationality
                            nil
                            (person-service/get-persons
                              (person-service/->FakePersonService)
                              (distinct (keep :person-oid applications)))
                            applications)))))))

(describe "Hakemuslistan lukuvuosimaksusuodatin, kun ETA-maiden koodeja ei saada koodistosta"
  (tags :unit)

  (let [hae-lista (fn [applications]
                    (with-redefs [koodisto/get-koodisto-options                       (constantly [])
                                  application-store/get-application-heading-list      (constantly applications)
                                  application-store/get-nationalities-for-applications (constantly {})
                                  kk-application-payment/get-kk-payment-states        (constantly {})
                                  aac/filter-authorized-by-session                    (fn [_ _ _ _ applications] applications)]
                      (-> (#'application-service/get-application-list-by-query
                            nil (person-service/->FakePersonService) nil nil nil nil {} {}
                            {:filters {:only-payment-obligated {:obligated true}}})
                          :filtered-applications
                          doall)))]
    (describe "tyhjä ja ei-tyhjä lista"
      (it "palauttaa tyhjän listan, kun suodatettavia hakemuksia ei ole"
        (should= [] (hae-lista [])))

      (it "epäonnistuu eikä näytä virheellisesti rajattua listaa, kun suodatettavia hakemuksia on"
        (should-throw clojure.lang.ExceptionInfo "Could not fetch country codes for ETA area"
          (hae-lista [{:id 1 :key "1" :person-oid "1.2.3.4.5.303"}]))))))
