(ns ataru.ovara.siirtotiedosto-spec
  (:require [ataru.applications.application-store :as application-store]
            [ataru.config.core :refer [config]]
            [ataru.fixtures.db.browser-test-db :as test-db]
            [ataru.forms.form-store :as form-store]
            [ataru.log.audit-log :as audit-log]
            [ataru.siirtotiedosto-service :as siirtotiedosto-service]
            [ataru.siirtotiedosto.siirtotiedosto-store :as siirtotiedosto-store]
            [speclj.core :refer [before-all describe it should= tags]])
  (:import
    (ataru.siirtotiedosto_service CommonSiirtotiedostoService)
    (fi.vm.sade.valinta.dokumenttipalvelu SiirtotiedostoPalvelu)
    (fi.vm.sade.valinta.dokumenttipalvelu.dto ObjectMetadata)))

(defn create-mock-siirtotiedosto-client [config]
  (proxy
    [SiirtotiedostoPalvelu]
    [(-> config :siirtotiedostot :aws-region)
     (-> config :siirtotiedostot :s3-bucket)
     (-> config :siirtotiedostot :transferFileTargetRoleArn)]
    (saveSiirtotiedosto [_ _ _ _ _ _ _]
      (new ObjectMetadata
           "key"
           "documentId"
           ["tag"]
           nil
           0
           "var6"))))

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

          (it "should re-export an older form version used by a new application while ignoring new unused form versions"
              (Thread/sleep 50)
              (form-store/create-new-form! test-db/form2)
              (application-store/add-application (assoc test-db/application1 :person-oid "9.9.9") [] test-db/form1 {} audit-logger nil)
              (Thread/sleep 50)
              (let [previous-success (siirtotiedosto-store/get-latest-successful-data)
                    siirtotiedosto-client (create-mock-siirtotiedosto-client config)
                    siirtotiedosto-service (CommonSiirtotiedostoService. siirtotiedosto-client)
                    result (siirtotiedosto-service/create-next-siirtotiedosto siirtotiedosto-service)
                    forms-only-result (siirtotiedosto-service/siirtotiedosto-forms
                                        siirtotiedosto-service
                                        {:window-start   (:window-start result)
                                         :window-end     (:window-end result)
                                         :execution-uuid "manual-forms-window-test"})]
                (should= true (:success result))
                (should= (:window-end previous-success) (:window-start result))
                (should= 1 (get-in result [:info :applications]))
                (should= 1 (get-in result [:info :forms]))
                (should= true (:success forms-only-result))
                (should= 1 (:total-count forms-only-result))))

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
