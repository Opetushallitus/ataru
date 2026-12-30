(ns ataru.maksut.maksut-reminder-job
  (:require [ataru.applications.application-store :as application-store]
            [ataru.background-job.email-job :as email-job]
            [ataru.background-job.job :as job]
            [ataru.config.url-helper :as url-helper]
            [ataru.db.db :as db]
            [ataru.config.core :refer [config]]
            [ataru.email.application-email :as application-email]
            [ataru.maksut.maksut-protocol :as maksut-protocol]
            [ataru.maksut.maksut-store :as maksut-store]
            [ataru.maksut.maksut-util :as maksut-util]
            [clojure.java.jdbc :as jdbc]
            [clojure.string :as str]
            [taoensso.timbre :as log]))

(declare connection)

(defn start-email-job [job-runner conn email]
  (job/start-job job-runner
                 conn
                 (:type email-job/job-definition)
                 email))

(defn- get-either [m hyphen-key underscore-key]
  (if (contains? m hyphen-key)
    (get m hyphen-key)
    (get m underscore-key)))

(defn- send-reminder [reminder lasku job-runner]
  (let [lang (:lang reminder)
        metadata (:metadata lasku)
        {:keys [amount vat]} (maksut-util/lasku-totals lasku)
        form-name (get-either metadata :form-name :form_name)
        order-id-prefix (get-either metadata :order-id-prefix :order_id_prefix)
        email (application-email/create-decision-email
                {:origin (:origin lasku)
                 :message (:message reminder)
                 :form-name (get form-name (keyword lang))
                 :payment-url (url-helper/resolve-url :maksut-service.hakija-get-by-secret (:secret lasku) lang)
                 :amount amount
                 :vat vat
                 :due-date (->> (str/split (:due_date lasku) #"-")
                                (reverse)
                                (str/join \.))
                 :order-id-prefix order-id-prefix
                 :reminder true
                 :application-id (:application-id reminder)
                 :application-oid (:application-key reminder)})]
    (jdbc/with-db-transaction
      [connection {:datasource (db/get-datasource :db)}]
      (start-email-job job-runner connection email)
      (application-store/add-application-event-in-tx
        connection
        {:application-key (:application-key reminder)
         :event-type      "decision-payment-reminder-sent"
         :review-key      (str (:order_id lasku))}
        nil)
      (maksut-store/set-reminder-handled-in-tx connection (:id reminder) "sent"))))

(defn- handle-reminder [reminder {:keys [maksut-service] :as job-runner}]
  (log/info "Handling reminder for payment" (:order-id reminder) ", reminder id" (:id reminder))
  (if-let [lasku (first
                   (filter #(= (:order_id %) (:order-id reminder))
                           (maksut-protocol/list-laskut-by-application-key maksut-service (:application-key reminder))))]
    (if (= :active (:status lasku))
      (send-reminder reminder lasku job-runner)
      (maksut-store/set-reminder-handled (:id reminder) (name (:status lasku))))
    (log/warn "No invoice found for " reminder)))

(defn- try-handle-reminder
  "Palauttaa poikkeuksen, jos muistutuksen käsittely epäonnistui, muuten nil."
  [reminder job-runner]
  (try
    (handle-reminder reminder job-runner)
    nil
    (catch InterruptedException e
      (throw e))
    (catch Exception e
      (log/error e "Handling reminder failed for payment" (:order-id reminder) ", reminder id" (:id reminder))
      e)))

(defn handler
  "Yhden muistutuksen virhe ei estä muiden käsittelyä. Jos jokin epäonnistui, heitetään lopuksi
   poikkeus, jotta jobi yritetään uudelleen. Jo käsitellyt muistutukset eivät tule uudelleen käsittelyyn."
  [_ job-runner]
  (let [payment-reminders (maksut-store/get-payment-reminders)
        failures          (doall (keep #(try-handle-reminder % job-runner) payment-reminders))]
    (when (seq failures)
      (throw (ex-info (str "Handling " (count failures) " of " (count payment-reminders) " payment reminders failed")
                      {}
                      (first failures))))))

(def job-cron (get-in config [:jobs :payment-reminder-cron]))

(def job-definition {:handler  handler
                     :type     (-> *ns* ns-name str)
                     :schedule job-cron})
