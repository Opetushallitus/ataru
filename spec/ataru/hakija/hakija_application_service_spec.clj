(ns ataru.hakija.hakija-application-service-spec
  (:require [ataru.files.file-store :as file-store]
            [ataru.hakija.hakija-application-service :as hakija-application-service]
            [ataru.applications.automatic-eligibility :as automatic-eligibility]
            [ataru.email.application-email-jobs :as application-email]
            [ataru.kk-application-payment.kk-application-payment-status-updater-job :as kk-application-payment-status-updater-job]
            [ataru.tutkintojen-tunnustaminen.tutkintojen-tunnustaminen-store :as tutkintojen-tunnustaminen-store]
            [ataru.virkailija.authentication.virkailija-edit :as virkailija-edit]
            [ataru.attachment-deadline.attachment-deadline-protocol :as attachment-deadline]
            [ataru.tarjonta-service.tarjonta-protocol :as tarjonta-service]
            [ataru.tarjonta-service.hakuaika :as hakuaika]
            [ataru.time :as time]
            [ataru.time.coerce :as coerce]
            [speclj.core :refer [around describe it should should-not should-be should-be-nil should-not-be should-contain should=
                                  with-stubs stub should-have-invoked should-not-have-invoked]]))

(def edited-cannot-edit-questions #'hakija-application-service/edited-cannot-edit-questions)
(def start-hakija-edit-jobs #'hakija-application-service/start-hakija-edit-jobs)
(def start-virkailija-edit-jobs #'hakija-application-service/start-virkailija-edit-jobs)
(def remove-orphan-attachments-when-stored #'hakija-application-service/remove-orphan-attachments-when-stored)
(def edit-deadline #'hakija-application-service/edit-deadline)
(def edit-time #'hakija-application-service/edit-time)
(def editable-fields? #'hakija-application-service/editable-fields?)
(def oppija-session-field-values #'hakija-application-service/oppija-session-field-values)
(def form-with-followup {:content [{:id      "id"
                                    :options [{:value 0 :followups [{:id          "followup-id"
                                                                     :cannot-view true
                                                                     :followup-of "id"
                                                                     :option-value 0}]}
                                              {:value 1}]}]})

(def followup-answer {:key                               "followup-id_1"
                      :value                             "old-value"
                      :original-followup                 "followup-id"
                      :duplikoitu-followup-hakukohde-oid "1"})
(defn- create-per-hakukohde-answer [id hakukohde answer-value]
  {:key (str id "_" hakukohde)
   :original-question id
   :duplikoitu-kysymys-hakukohde-oid hakukohde
   :value answer-value})

(describe "edited-cannot-edit-questions"
  (describe "old application does not have an answer"
    (describe "text field"
      (it "should allow empty text in new answer"
        (let [new-answer      ""
              new-application {:answers [{:key   "id"
                                          :value new-answer}]}
              old-application {:answers []}
              form            {:content [{:id          "id"
                                          :cannot-edit true}]}]
          (should-be empty? (edited-cannot-edit-questions new-application old-application form))))
      (it "should not allow any text in new answer"
        (let [new-answer      "Vastaus"
              new-application {:answers [{:key   "id"
                                          :value new-answer}]}
              old-application {:answers []}
              form            {:content [{:id          "id"
                                          :cannot-edit true}]}]
          (should-not-be empty? (edited-cannot-edit-questions new-application old-application form)))))
    (describe "repeatable text field"
      (it "should allow empty text in new answer"
        (let [new-answer      ["" ""]
              new-application {:answers [{:key   "id"
                                          :value new-answer}]}
              old-application {:answers []}
              form            {:content [{:id          "id"
                                          :cannot-edit true}]}]
          (should-be empty? (edited-cannot-edit-questions new-application old-application form))))
      (it "should not allow any text in new answer"
        (let [new-answer      ["Vastaus" ""]
              new-application {:answers [{:key   "id"
                                          :value new-answer}]}
              old-application {:answers []}
              form            {:content [{:id          "id"
                                          :cannot-edit true}]}]
          (should-not-be empty? (edited-cannot-edit-questions new-application old-application form)))))
    (describe "(repeatable) text field in question group"
      (it "should allow empty text in new answer"
        (let [new-answer      [["" ""] [""]]
              new-application {:answers [{:key   "id"
                                          :value new-answer}]}
              old-application {:answers []}
              form            {:content [{:id          "id"
                                          :cannot-edit true}]}]
          (should-be empty? (edited-cannot-edit-questions new-application old-application form))))
      (it "should not allow any text in new answer"
        (let [new-answer      [["" "Vastaus"] [""]]
              new-application {:answers [{:key   "id"
                                          :value new-answer}]}
              old-application {:answers []}
              form            {:content [{:id          "id"
                                          :cannot-edit true}]}]
          (should-not-be empty? (edited-cannot-edit-questions new-application old-application form)))))))

(describe "merge-unviewable-answers-from-previous"
  (describe "question is cannot-view"
    (it "copies answer value from old application when new application doesn't have answer"
      (let [form            {:content [{:id          "id"
                                        :cannot-view true}]}
            old-application {:answers [{:key   "id"
                                        :value "old-value"}]}
            new-application {:answers [{:key   "id"
                                        :value nil}]}
            answers         (:answers (hakija-application-service/merge-unviewable-answers-from-previous new-application old-application form))]
        (should= 1 (count answers))
        (should-contain {:key "id" :value "old-value"} answers)))

    (describe "per-hakukohde followup"
      (it "removes answer when hakukohde is removed in new application"
        (let [old-application {:answers   [followup-answer]
                               :hakukohde ["1"]}
              new-application {:answers   []
                               :hakukohde []}
              answers         (:answers (hakija-application-service/merge-unviewable-answers-from-previous new-application old-application form-with-followup))]
          (should= 0 (count answers))))

      (it "copies answer value from old application when new application doesn't have answer"
        (let [old-application {:answers   [followup-answer]
                               :hakukohde ["1"]}
              new-application {:answers   [{:key                               "followup-id_1"
                                            :value                             nil
                                            :original-followup                 "followup-id"
                                            :duplikoitu-followup-hakukohde-oid "1"}]
                               :hakukohde ["1"]}
              answers         (:answers (hakija-application-service/merge-unviewable-answers-from-previous new-application old-application form-with-followup))]
          (should= 1 (count answers))
          (should-contain followup-answer answers)))

      (it "replaces old answer value with value from new application"
        (let [old-application {:answers   [followup-answer]
                               :hakukohde ["1"]}
              new-application {:answers   [{:key                               "followup-id_1"
                                            :value                             "new-value"
                                            :original-followup                 "followup-id"
                                            :duplikoitu-followup-hakukohde-oid "1"}]
                               :hakukohde ["1"]}
              answers         (:answers (hakija-application-service/merge-unviewable-answers-from-previous new-application old-application form-with-followup))]
          (should= 1 (count answers))
          (should-contain {:key                               "followup-id_1"
                           :value                             "new-value"
                           :original-followup                 "followup-id"
                           :duplikoitu-followup-hakukohde-oid "1"} answers)))

      (it "does not copy followup answer value from old application when new application has answered different option parent of followup"
          (let [old-application {:answers   [followup-answer
                                             (create-per-hakukohde-answer "id" "1" 0)]
                                 :hakukohde ["1"]}
                new-application {:answers   [(create-per-hakukohde-answer "id" "1" 1)]
                                 :hakukohde ["1"]}
                answers         (:answers (hakija-application-service/merge-unviewable-answers-from-previous new-application old-application form-with-followup))]
            (should= 1 (count answers))
            (should-contain (create-per-hakukohde-answer "id" "1" 1) answers)))

      (it "copies followup answer value from old application when new application has multiple parents with different values but with same application target"
          (let [old-application {:answers   [followup-answer
                                             (create-per-hakukohde-answer "id" "1" 0)]
                                 :hakukohde ["1"]}
                new-application {:answers   [(create-per-hakukohde-answer "id" "2" 1)
                                             (create-per-hakukohde-answer "id" "1" 0)]
                                 :hakukohde ["1" "2"]}
                answers         (:answers (hakija-application-service/merge-unviewable-answers-from-previous new-application old-application form-with-followup))]
            (should= 3 (count answers))
            (should-contain followup-answer answers)))

      (it "does not copy followup answer value from old application when new application has multiple parents with different values but with same application target"
          (let [old-application {:answers   [followup-answer
                                             (create-per-hakukohde-answer "id" "1" 0)]
                                 :hakukohde ["1"]}
                new-application {:answers   [(create-per-hakukohde-answer "id" "2" 0)
                                             (create-per-hakukohde-answer "id" "1" 1)]
                                 :hakukohde ["1" "2"]}
                answers         (:answers (hakija-application-service/merge-unviewable-answers-from-previous new-application old-application form-with-followup))]
            (should= 2 (count answers))
            (should-contain (create-per-hakukohde-answer "id" "1" 1) answers)
            (should-contain (create-per-hakukohde-answer "id" "2" 0) answers)))

      (it "does not copy followup answer value from old application when new application has multiple parents with different values but not same application target"
          (let [old-application {:answers   [followup-answer
                                             (create-per-hakukohde-answer "id" "1" 0)]
                                 :hakukohde ["1"]}
                new-application {:answers   [(create-per-hakukohde-answer "id" "2" 0)
                                             (create-per-hakukohde-answer "id" "3" 1)]
                                 :hakukohde ["1" "2" "3"]}
                answers         (:answers (hakija-application-service/merge-unviewable-answers-from-previous new-application old-application form-with-followup))]
            (should= 2 (count answers))
            (should-contain (create-per-hakukohde-answer "id" "3" 1) answers)
            (should-contain (create-per-hakukohde-answer "id" "2" 0) answers))))))

(describe "start-hakija-edit-jobs"
  (with-stubs)

  (it "re-triggers the kk application payment status update for the edited application"
    (with-redefs [application-email/start-email-edit-confirmation-job
                  (stub :start-email-edit-confirmation-job)

                  tutkintojen-tunnustaminen-store/start-tutkintojen-tunnustaminen-edit-job
                  (stub :start-tutkintojen-tunnustaminen-edit-job)

                  tutkintojen-tunnustaminen-store/start-tutu-application-edit-job
                  (stub :start-tutu-application-edit-job)

                  hakija-application-service/start-attachment-finalizer-job
                  (stub :start-attachment-finalizer-job)

                  automatic-eligibility/start-automatic-eligibility-if-ylioppilas-job
                  (stub :start-automatic-eligibility-if-ylioppilas-job)

                  kk-application-payment-status-updater-job/start-update-kk-payment-status-for-application-id-job
                  (stub :start-update-kk-payment-status-for-application-id-job)]
      (start-hakija-edit-jobs :attachment-deadline-service :koodisto-cache :tarjonta-service
                              :organization-service :ohjausparametrit-service :job-runner
                              "application-id" "application-key" {:person-oid "1.2.246.562.24.00000000001"})
      (should-have-invoked :start-update-kk-payment-status-for-application-id-job
                           {:with [:job-runner "application-id"]})))

  (it "does not start the kk application payment status update when the application has no person-oid yet"
    (with-redefs [application-email/start-email-edit-confirmation-job
                  (stub :start-email-edit-confirmation-job)

                  tutkintojen-tunnustaminen-store/start-tutkintojen-tunnustaminen-edit-job
                  (stub :start-tutkintojen-tunnustaminen-edit-job)

                  tutkintojen-tunnustaminen-store/start-tutu-application-edit-job
                  (stub :start-tutu-application-edit-job)

                  hakija-application-service/start-attachment-finalizer-job
                  (stub :start-attachment-finalizer-job)

                  automatic-eligibility/start-automatic-eligibility-if-ylioppilas-job
                  (stub :start-automatic-eligibility-if-ylioppilas-job)

                  kk-application-payment-status-updater-job/start-update-kk-payment-status-for-application-id-job
                  (stub :start-update-kk-payment-status-for-application-id-job)]
      (start-hakija-edit-jobs :attachment-deadline-service :koodisto-cache :tarjonta-service
                              :organization-service :ohjausparametrit-service :job-runner
                              "application-id" "application-key" {:person-oid nil})
      (should-not-have-invoked :start-update-kk-payment-status-for-application-id-job))))

(describe "start-virkailija-edit-jobs"
  (with-stubs)

  (it "starts the kk application payment status update when the application already has a person-oid"
    (with-redefs [virkailija-edit/invalidate-virkailija-update-and-rewrite-secret
                  (stub :invalidate-virkailija-update-and-rewrite-secret)

                  hakija-application-service/start-person-creation-job
                  (stub :start-person-creation-job)

                  hakija-application-service/start-attachment-finalizer-job
                  (stub :start-attachment-finalizer-job)

                  automatic-eligibility/start-automatic-eligibility-if-ylioppilas-job
                  (stub :start-automatic-eligibility-if-ylioppilas-job)

                  kk-application-payment-status-updater-job/start-update-kk-payment-status-for-application-id-job
                  (stub :start-update-kk-payment-status-for-application-id-job)]
      (start-virkailija-edit-jobs :job-runner :virkailija-secret "application-id"
                                  {:person-oid "1.2.246.562.24.00000000001"})
      (should-have-invoked :start-update-kk-payment-status-for-application-id-job
                           {:with [:job-runner "application-id"]})
      (should-not-have-invoked :start-person-creation-job)))

  (it "starts person creation instead when the application has no person-oid yet"
    (with-redefs [virkailija-edit/invalidate-virkailija-update-and-rewrite-secret
                  (stub :invalidate-virkailija-update-and-rewrite-secret)

                  hakija-application-service/start-person-creation-job
                  (stub :start-person-creation-job)

                  hakija-application-service/start-attachment-finalizer-job
                  (stub :start-attachment-finalizer-job)

                  automatic-eligibility/start-automatic-eligibility-if-ylioppilas-job
                  (stub :start-automatic-eligibility-if-ylioppilas-job)

                  kk-application-payment-status-updater-job/start-update-kk-payment-status-for-application-id-job
                  (stub :start-update-kk-payment-status-for-application-id-job)]
      (start-virkailija-edit-jobs :job-runner :virkailija-secret "application-id"
                                  {:person-oid nil})
      (should-have-invoked :start-person-creation-job {:with [:job-runner "application-id"]})
      (should-not-have-invoked :start-update-kk-payment-status-for-application-id-job))))

(def ^:private application-with-attachments
  {:key     "application-key"
   :answers [{:key       "attachment-id"
              :fieldType "attachment"
              :value     ["kept-key" "orphan-key"]}]})

(def ^:private application-with-orphaned-attachment
  {:key     "application-key"
   :answers [{:key       "attachment-id"
              :fieldType "attachment"
              :value     ["kept-key"]}]})

(defn- with-recorded-deletions
  [delete-file-fn body-fn]
  (let [deleted-keys (atom [])]
    (with-redefs [file-store/delete-file (fn [_ attachment-key]
                                           (swap! deleted-keys conj attachment-key)
                                           (delete-file-fn attachment-key))]
      {:result (body-fn)
       :deleted @deleted-keys})))

(describe "remove-orphan-attachments-when-stored"
  (it "does not remove attachments when storing the application failed"
    (let [store-result {:passed?  false
                        :failures ["Selection limit reached"]
                        :key      "application-key"
                        :code     :selection-limit-reached}
          {:keys [result deleted]} (with-recorded-deletions
                                     (constantly nil)
                                     #(remove-orphan-attachments-when-stored
                                       nil
                                       application-with-orphaned-attachment
                                       application-with-attachments
                                       store-result))]
      (should= [] deleted)
      (should= store-result result)))

  (it "removes orphan attachments when the application was stored"
    (let [store-result {:passed? true :id 1 :key "application-key"}
          {:keys [result deleted]} (with-recorded-deletions
                                     (constantly nil)
                                     #(remove-orphan-attachments-when-stored
                                       nil
                                       application-with-orphaned-attachment
                                       application-with-attachments
                                       store-result))]
      (should= ["orphan-key"] deleted)
      (should= store-result result)))

  (it "returns the store result and does not throw when deletion fails"
    (let [store-result {:passed? true :id 1 :key "application-key"}
          {:keys [result deleted]} (with-recorded-deletions
                                     (fn [attachment-key]
                                       (throw (RuntimeException. (str "Liiteri unavailable for " attachment-key))))
                                     #(remove-orphan-attachments-when-stored
                                       nil
                                       application-with-orphaned-attachment
                                       application-with-attachments
                                       store-result))]
      (should= ["orphan-key"] deleted)
      (should= store-result result))))


(def ^:private day-millis (* 24 3600 1000))

(defn- deadline-services [attachment-deadline-millis]
  [(reify attachment-deadline/AttachmentDeadlineServiceProtocol
     (get-field-deadlines [_ _])
     (get-field-deadlines-authorized [_ _ _ _ _ _])
     (attachment-deadline-for-hakuaika [_ _ _ _]
       (some-> attachment-deadline-millis coerce/from-long))
     (per-application-attachment-deadline [_ _ _]))
   (reify tarjonta-service/TarjontaService
     (get-haku [_ oid] {:oid oid}))])

(defn- form-with-hakuaika [hakuaika]
  {:tarjonta {:hakukohteet [{:oid "hakukohde-1" :hakuaika hakuaika}
                            {:oid "hakukohde-2" :hakuaika {:on true :end (+ (System/currentTimeMillis) (* 30 day-millis))}}]}})

(describe "edit-deadline"
  (it "is the end of the ongoing hakuaika of the applied hakukohteet"
    (let [end                    (+ (System/currentTimeMillis) (* 2 day-millis))
          [deadlines tarjonta]   (deadline-services (+ (System/currentTimeMillis) (* 10 day-millis)))]
      (should= end (edit-deadline deadlines tarjonta
                                  {:key "key" :haku "haku" :hakukohde ["hakukohde-1"]}
                                  (form-with-hakuaika {:on true :end end})
                                  {}))))

  (it "is the latest attachment deadline in the future when hakuaika has ended"
    (let [attachment-deadline  (+ (System/currentTimeMillis) (* 3 day-millis))
          field-deadline       (+ (System/currentTimeMillis) (* 5 day-millis))
          [deadlines tarjonta] (deadline-services attachment-deadline)]
      (should= attachment-deadline
               (edit-deadline deadlines tarjonta
                              {:key "key" :haku "haku" :hakukohde ["hakukohde-1"]}
                              (form-with-hakuaika {:on false :end (- (System/currentTimeMillis) day-millis)})
                              {}))
      (should= field-deadline
               (edit-deadline deadlines tarjonta
                              {:key "key" :haku "haku" :hakukohde ["hakukohde-1"]}
                              (form-with-hakuaika {:on false :end (- (System/currentTimeMillis) day-millis)})
                              {"liite" {:deadline (coerce/from-long field-deadline)}}))))

  (it "is the deadline set for a field of the form when it is the latest one"
    (let [attachment-deadline  (+ (System/currentTimeMillis) (* 3 day-millis))
          [deadlines tarjonta] (deadline-services attachment-deadline)
          form                 (assoc (form-with-hakuaika {:on false :end (- (System/currentTimeMillis) day-millis)})
                                      :content [{:id "liite" :fieldType "attachment" :params {:deadline "1.1.2099 12:00"}}])]
      (should= (.toEpochMilli (java.time.Instant/parse "2099-01-01T10:00:00Z"))
               (edit-deadline deadlines tarjonta
                              {:key "key" :haku "haku" :hakukohde ["hakukohde-1"]}
                              form
                              {}))))

  (it "is nil when the ongoing hakuaika has no end"
    (let [[deadlines tarjonta] (deadline-services (+ (System/currentTimeMillis) day-millis))]
      (should= nil (edit-deadline deadlines tarjonta
                                  {:key "key" :haku "haku" :hakukohde ["hakukohde-1"]}
                                  (form-with-hakuaika {:on true :end nil})
                                  {}))))

  (it "is the latest passed deadline when all deadlines have passed"
    (let [passed-deadline      (- (System/currentTimeMillis) day-millis)
          [deadlines tarjonta] (deadline-services passed-deadline)]
      (should= passed-deadline (edit-deadline deadlines tarjonta
                                              {:key "key" :haku "haku" :hakukohde ["hakukohde-1"]}
                                              (form-with-hakuaika {:on false :end (- (System/currentTimeMillis) day-millis)})
                                              {})))))

; 3.12.2026 klo 13:40 Suomen aikaa
(def ^:private now-millis (.toEpochMilli (java.time.Instant/parse "2026-12-03T11:40:00Z")))
(def ^:private four-hours-seconds (* 4 3600))

(describe "edit-time"
  (around [it]
    (time/set-fixed-now! (java.time.Instant/ofEpochMilli now-millis))
    (try (it) (finally (time/reset-now!))))

  (it "is the end of the session when the deadline is later"
    (should= {:deadline-first? false
              :until           {:fi "3.12.2026 klo 17:40"
                                :sv "3.12.2026 kl. 17:40 UTC+2"
                                :en "Dec. 3, 2026 at 05:40 PM UTC+2"}}
             (edit-time (+ now-millis day-millis) four-hours-seconds false true)))

  (it "is the end of the session when there is no deadline"
    (should= (hakuaika/millis->localized-date-time (+ now-millis (* 1000 four-hours-seconds)))
             (:until (edit-time nil four-hours-seconds false true))))

  (it "is the deadline when it is before the end of the session"
    (let [deadline (+ now-millis (* 3600 1000))]
      (should= {:deadline-first? true
                :until           (hakuaika/millis->localized-date-time deadline)}
               (edit-time deadline four-hours-seconds false true))))

  (it "is the end of the session when the deadline has passed but fields without a deadline are editable"
    (should= {:deadline-first? false
              :until           (hakuaika/millis->localized-date-time (+ now-millis (* 1000 four-hours-seconds)))}
             (edit-time (- now-millis 1000) four-hours-seconds false true)))

  (it "ignores the deadline while the application is in processing"
    (should= {:deadline-first? false
              :until           (hakuaika/millis->localized-date-time (+ now-millis (* 1000 four-hours-seconds)))}
             (edit-time (+ now-millis (* 3600 1000)) four-hours-seconds true true)))

  (it "is nil when no field can be edited"
    (should-be-nil (edit-time (+ now-millis day-millis) four-hours-seconds false false))
    (should-be-nil (edit-time (- now-millis 1000) four-hours-seconds true nil))))

(describe "editable-fields?"
  (it "finds a visible field the applicant can edit"
    (should (editable-fields? {:content [{:fieldClass "wrapperElement"
                                          :children   [{:fieldClass "formField" :id "a" :cannot-edit true}
                                                       {:fieldClass "formField" :id "lupa" :cannot-edit false}]}]})))

  (it "ignores locked, hidden and non-form fields"
    (should-not (editable-fields? {:content [{:fieldClass "formField" :id "a" :cannot-edit true}
                                             {:fieldClass "formField" :id "b" :cannot-edit false :hidden true}
                                             {:fieldClass "formField" :id "c" :cannot-edit false :params {:hidden true}}
                                             {:fieldClass "infoElement" :id "d"}]}))))

(describe "oppija-session-field-values"
  (let [session {:logged-in true
                 :data      {:auth-type "strong"
                             :fields    {:first-name {:value "Aku" :locked true}
                                         :email      {:value "aku@example.com" :locked false}
                                         :home-town  {:value "" :locked true}}}}]
    (it "returns the locked, non-blank session fields when the application was submitted with the same authentication"
      (should= {"first-name" "Aku"}
               (oppija-session-field-values {:tunnistautuminen "strong"} session)))

    (it "returns nothing when the application was not submitted with the same authentication"
      (should= nil (oppija-session-field-values {:tunnistautuminen nil} session))
      (should= nil (oppija-session-field-values {:tunnistautuminen "eidas"} session)))))
