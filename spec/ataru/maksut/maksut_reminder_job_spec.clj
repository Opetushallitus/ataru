(ns ataru.maksut.maksut-reminder-job-spec
  (:require [ataru.applications.application-store :as application-store]
            [ataru.db.db :as db]
            [ataru.maksut.maksut-protocol :as maksut-protocol]
            [ataru.maksut.maksut-reminder-job :as maksut-reminder-job]
            [ataru.maksut.maksut-store :as maksut-store]
            [ataru.time :as c]
            [clojure.java.jdbc :as jdbc]
            [ataru.background-job.job :as job]
            [com.stuartsierra.component :as component]
            [ataru.log.audit-log :as audit-log]
            [speclj.core :refer [describe should tags it should= after around with-stubs stub should-contain should-have-invoked should-not-contain should-not-have-invoked]]
            [clojure.string :as string]
            [ataru.translations.texts :refer [astu-decision-email]]
            [speclj.stub :as stub]))

(declare conn)
(declare spec)

(defn- clear! []
  (jdbc/with-db-transaction [conn {:datasource (db/get-datasource :db)}]
                            (jdbc/delete! conn :payment_reminders [])))

(defn start-runner-job [_ _ _ _])

(defrecord FakeJobRunner []
  component/Lifecycle

  job/JobRunner
  (start-job [this conn job-type initial-state]
    (start-runner-job this conn job-type initial-state)))

(def runner
  (map->FakeJobRunner {}))

(defn- astu-lasku [application-key order-id]
  {:order_id   order-id
   :first_name "Timo"
   :last_name  "Testi"
   :amount     "161.00"
   :status     :active
   :due_date   (str (c/today))
   :origin     "astu"
   :reference  application-key
   :secret     "lasku-secret"
   :metadata   {:form-name {:fi "Testilomake"} :order-id-prefix "LUSA"}})

(defn- add-reminder! [application-key order-id]
  (maksut-store/add-payment-reminder {:application-key    application-key
                                      :application-id     123
                                      :message            ""
                                      :lang               "fi"
                                      :send-reminder-time (c/today-at 10 0)
                                      :order-id           order-id}))

(defn- run-with-laskut!
  "Ajaa jobin annetuilla laskuilla (hakemusavain -> laskut, tai poikkeus). Palauttaa lähetettyjen
   viestien sisällöt ja jobin mahdollisesti heittämän poikkeuksen."
  [laskut-by-application-key]
  (let [bodies (atom [])]
    (with-redefs [maksut-protocol/list-laskut-by-application-key
                  (fn [_ application-key]
                    (let [laskut (get laskut-by-application-key application-key)]
                      (if (instance? Exception laskut) (throw laskut) laskut)))
                  maksut-reminder-job/start-email-job
                  (fn [_ _ emails] (swap! bodies into (map :body emails)))
                  application-store/add-application-event-in-tx (constantly nil)
                  application-store/get-application
                  (constantly {:lang "fi" :answers [{:key "email" :value "testi@testi.fi"}]})]
      (let [exception (try (maksut-reminder-job/handler nil runner) nil
                           (catch Exception e e))]
        {:bodies @bodies :exception exception}))))

(describe "maksut-reminder-job"
          (tags :unit :maksut-reminder)
          (with-stubs)

          (after
            (clear!))

          (around [spec]
                  (with-redefs [audit-log/log (fn [_ _])]
                    (spec)))


          (it "should set handled_at for handled reminders"
              (with-redefs [maksut-protocol/list-laskut-by-application-key (stub
                                                                             :list-laskut
                                                                             {:return
                                                                              [{:order_id "TTUtesti-2"
                                                                                :first_name "Timo"
                                                                                :last_name "Testi"
                                                                                :amount 123
                                                                                :status :active
                                                                                :due_date (str (c/today))
                                                                                :origin "tutu"
                                                                                :reference "testihakemus"}]})
                            maksut-reminder-job/start-email-job (stub :start-email-job)
                            application-store/add-application-event-in-tx (stub :add-application-event)
                            application-store/get-application (stub :get-application
                                                                    {:invoke #(if (= %1 123)
                                                                                {:lang "fi"
                                                                                 :answers [{:key "email" :value "testi@testi.fi"}]}
                                                                                (throw (Exception. (str %1 " :get-application stub"))))})]
                (maksut-store/add-payment-reminder {:application-key "testihakemus"
                                                    :application-id 123
                                                    :message ""
                                                    :lang ""
                                                    :send-reminder-time (c/today-at 10 0)
                                                    :order-id "TTUtesti-2"})
                (maksut-reminder-job/handler nil runner)
                (should= 0 (count (maksut-store/get-payment-reminders)))
                (should-have-invoked :start-email-job {:times 1})))

          (it "should not send reminder if invoice has been paid"
              (with-redefs [maksut-protocol/list-laskut-by-application-key (stub
                                                                             :list-laskut
                                                                             {:return
                                                                              [{:order_id "TTUtesti-2"
                                                                                :first_name "Timo"
                                                                                :last_name "Testi"
                                                                                :amount 123
                                                                                :status :paid
                                                                                :due_date (str (c/today))
                                                                                :origin "tutu"
                                                                                :reference "testihakemus"}]})
                            maksut-reminder-job/start-email-job (stub :start-email-job)
                            maksut-store/set-reminder-handled (stub :set-reminder-handled)]
                (maksut-store/add-payment-reminder {:application-key "testihakemus"
                                                    :application-id 123
                                                    :message ""
                                                    :lang ""
                                                    :send-reminder-time (c/today-at 10 0)
                                                    :order-id "TTUtesti-2"})
                (maksut-reminder-job/handler nil runner)
                (should-have-invoked :set-reminder-handled {:with [:* "paid"]})
                (should-not-have-invoked :start-email-job)))

          (it "should send astu reminder when amount is a string and there is no vat"
              (add-reminder! "astu-hakemus" "LUSA-1")
              (let [{:keys [bodies exception]} (run-with-laskut! {"astu-hakemus" [(astu-lasku "astu-hakemus" "LUSA-1")]})]
                (should= nil exception)
                (should= 1 (count bodies))
                (should-contain "161,00€" (first bodies))
                (should-not-contain "sis. alv" (first bodies))
                (should= 0 (count (maksut-store/get-payment-reminders)))))

          (it "should include vat in the astu reminder amount when vat is a string"
              (add-reminder! "astu-hakemus" "LUSA-1")
              (let [lasku (assoc (astu-lasku "astu-hakemus" "LUSA-1") :amount "100.00" :vat "25.5")
                    {:keys [bodies exception]} (run-with-laskut! {"astu-hakemus" [lasku]})]
                (should= nil exception)
                (should= 1 (count bodies))
                (should-contain "125,50€ (sis. alv 25,5%)" (first bodies))))

          (it "should handle other reminders when some fail, and fail the job so that it is retried"
              (doseq [n [1 2 3]]
                (add-reminder! (str "hakemus-" n) (str "LUSA-" n)))
              (let [{:keys [bodies exception]} (run-with-laskut!
                                                 {"hakemus-1" (Exception. "maksut-palvelu ei vastaa")
                                                  "hakemus-2" [(astu-lasku "hakemus-2" "LUSA-2")]
                                                  "hakemus-3" (Exception. "maksut-palvelu ei vastaa")})]
                (should= 1 (count bodies))
                (should= "Handling 2 of 3 payment reminders failed" (ex-message exception))
                (should= #{"LUSA-1" "LUSA-3"} (set (map :order-id (maksut-store/get-payment-reminders))))))

          (it "should handle YKIAR-maksu reminder with correct metadata"
              (with-redefs [maksut-protocol/list-laskut-by-application-key (stub
                                                                             :list-laskut
                                                                             {:return
                                                                              [{:order_id "YKIARtesti-1"
                                                                                :first_name "Timo"
                                                                                :last_name "Testi"
                                                                                :amount 123.00
                                                                                :status :active
                                                                                :due_date (str (c/today))
                                                                                :origin "astu"
                                                                                :metadata {:form-name {:fi "YKIARlomake"}
                                                                                           :order_id_prefix "YKIAR"}
                                                                                :reference "testihakemus"}]})
                            maksut-reminder-job/start-email-job (stub :start-email-job)
                            application-store/add-application-event-in-tx (stub :add-application-event)
                            application-store/get-application (stub :get-application
                                                                    {:invoke #(if (= %1 123)
                                                                                {:lang "fi"
                                                                                 :answers [{:key "email" :value "testi@testi.fi"}]}
                                                                                (throw (Exception. (str %1 " :get-application stub"))))})]
                (maksut-store/add-payment-reminder {:application-key "testihakemus"
                                                    :application-id 123
                                                    :message ""
                                                    :lang "fi"
                                                    :send-reminder-time (c/today-at 10 0)
                                                    :order-id "YKIARtesti-1"})
                (maksut-reminder-job/handler nil runner)
                (should= 0 (count (maksut-store/get-payment-reminders)))
                (should-have-invoked :start-email-job {:times 1})
                (let [[_job-runner _conn emails] (stub/first-invocation-of :start-email-job)
                      email (first emails)]
                  (should= 1 (count emails))
                  (should= ["testi@testi.fi"] (:recipients email))
                  (should= (str (get-in astu-decision-email [:reminder-subject-prefix :fi])
                                ": "
                                (get-in astu-decision-email [:subject-ykiar :fi]))
                           (:subject email))
                  (should (string/includes? (:body email) "YKIARlomake"))
                  (should (string/includes? (:body email) "kielitutkinnot@oph.fi"))))))
