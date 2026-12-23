(ns ataru.ovara.siirtotiedosto-spec
  (:require [ataru.applications.application-store :as application-store]
            [ataru.config.core :refer [config]]
            [ataru.fixtures.db.browser-test-db :as test-db]
            [ataru.forms.form-store :as form-store]
            [ataru.log.audit-log :as audit-log]
            [ataru.siirtotiedosto-service :as siirtotiedosto-service]
            [ataru.siirtotiedosto.siirtotiedosto-store :as siirtotiedosto-store]
            [cheshire.core :as json]
            [speclj.core :refer [before-all describe it should= should-not= tags]])
  (:import
    (ataru.siirtotiedosto_service CommonSiirtotiedostoService)
    (fi.vm.sade.valinta.dokumenttipalvelu SiirtotiedostoPalvelu)
    (fi.vm.sade.valinta.dokumenttipalvelu.dto ObjectMetadata)))

(defn create-mock-siirtotiedosto-client
  ([config]
   (create-mock-siirtotiedosto-client config nil))
  ([config exported-form-ids]
   (proxy
     [SiirtotiedostoPalvelu]
     [(-> config :siirtotiedostot :aws-region)
      (-> config :siirtotiedostot :s3-bucket)
      (-> config :siirtotiedostot :transferFileTargetRoleArn)]
     (saveSiirtotiedosto [_ file-type _ _ _ stream _]
       (when (and exported-form-ids (= "lomake" file-type))
         (let [forms (json/parse-string (slurp stream) true)]
           (swap! exported-form-ids into (map :id forms))))
       (new ObjectMetadata "key" "documentId" ["tag"] nil 0 "var6")))))

(defn create-mock-siirtotiedosto-client-that-always-fails [config error-message]
  (proxy
    [SiirtotiedostoPalvelu]
    [(-> config :siirtotiedostot :aws-region)
     (-> config :siirtotiedostot :s3-bucket)
     (-> config :siirtotiedostot :transferFileTargetRoleArn)]
    (saveSiirtotiedosto [_ _ _ _ _ _ _]
      (throw (new RuntimeException error-message)))))

(def audit-logger (audit-log/new-dummy-audit-logger))

(describe "ovara-ajastus"
          (before-all
            (test-db/reset-test-db true)
            (Thread/sleep 1000)) ;This seems necessary, seems like the test below is run before the applications are persisted otherwise

          (tags :ovara :siirtotiedosto-app)
          (it "should persist a failed result when saving the siirtotiedosto fails unexpectedly"
              (let [previous-success (siirtotiedosto-store/get-latest-successful-data)
                    mocked-error-message "Surprising fail for testing purposes!"
                    siirtotiedosto-client (create-mock-siirtotiedosto-client-that-always-fails config mocked-error-message)
                    siirtotiedosto-service (CommonSiirtotiedostoService. siirtotiedosto-client)
                    result (siirtotiedosto-service/create-next-siirtotiedosto siirtotiedosto-service)]
                (should= false (:success result))
                (should= (:window-end previous-success) (:window-start result))
                (should= (:error-message result) mocked-error-message)))

          (it "should create next siirtotiedosto based on latest success and include only forms referenced by applications"
              (let [previous-success (siirtotiedosto-store/get-latest-successful-data)
                    siirtotiedosto-client (create-mock-siirtotiedosto-client config)
                    siirtotiedosto-service (CommonSiirtotiedostoService. siirtotiedosto-client)
                    result (siirtotiedosto-service/create-next-siirtotiedosto siirtotiedosto-service)]
                (should= true (:success result))
                (should= (:window-end previous-success) (:window-start result))
                (should= 5 (get-in result [:info :applications])) ;these amounts depend on initial fixture contents (9 forms in DB, only 2 used)
                (should= 2 (get-in result [:info :forms]))))

          (it "should re-export the referenced version once and omit the newer unused version of the same form"
              (Thread/sleep 50)
              (let [old-form test-db/form1
                    old-id   (:id old-form)]
                (doseq [person-oid ["9.9.9" "9.9.10"]]
                  (application-store/add-application
                    (assoc test-db/application1 :person-oid person-oid :form old-id)
                    [] old-form {} audit-logger nil))
                (let [new-form (form-store/create-new-form!
                                 (assoc-in old-form [:name :fi] "Uudempi käyttämätön versio")
                                 (:key old-form))]
                  (should= (:key old-form) (:key new-form))
                  (should-not= old-id (:id new-form)))
                (Thread/sleep 50)
                (let [previous-success (siirtotiedosto-store/get-latest-successful-data)
                      exported-ids     (atom [])
                      service          (CommonSiirtotiedostoService. (create-mock-siirtotiedosto-client config exported-ids))
                      result           (siirtotiedosto-service/create-next-siirtotiedosto service)]
                  (should= true (:success result))
                  (should= (:window-end previous-success) (:window-start result))
                  (should= 2 (get-in result [:info :applications]))
                  (should= 1 (get-in result [:info :forms]))
                  (should= [old-id] @exported-ids)

                  (reset! exported-ids [])
                  (let [forms-only-result (siirtotiedosto-service/siirtotiedosto-forms
                                            service
                                            {:window-start   (:window-start result)
                                             :window-end     (:window-end result)
                                             :execution-uuid "manual-forms-window-test"})]
                    (should= true (:success forms-only-result))
                    (should= 1 (:total-count forms-only-result))
                    (should= [old-id] @exported-ids)))))

          (it "should export 0 applications and 0 forms when only unused form versions were saved in the window"
              (Thread/sleep 50)
              (form-store/create-new-form! test-db/form2)
              (Thread/sleep 50)
              (let [siirtotiedosto-client (create-mock-siirtotiedosto-client config)
                    siirtotiedosto-service (CommonSiirtotiedostoService. siirtotiedosto-client)
                    result (siirtotiedosto-service/create-next-siirtotiedosto siirtotiedosto-service)]
                (should= true (:success result))
                (should= 0 (get-in result [:info :applications]))
                (should= 0 (get-in result [:info :forms])))))
