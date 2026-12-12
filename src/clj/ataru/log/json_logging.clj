(ns ataru.log.json-logging
  "JSON-muotoinen lokitus stdoutiin, yksi JSON-olio per rivi. Käytössä ovara-eräajossa
  (ataru.siirtotiedosto-app), jonka stdout päätyy CloudWatchiin. Kentät ovat samat kuin
  suorituspalvelun JSON-lokeissa: time, level, logger, message, lokituskonteksti
  (timbre/*context*) juuritason kenttinä sekä virheen stack_trace rivitaulukkona.
  Cloud-basen ovara-metrics-stackin metriikkasuodattimet käyttävät kenttiä level ja
  logMetricsOperation."
  (:require [cheshire.core :as json]
            [clojure.string :as string]
            [taoensso.timbre :as timbre])
  (:import (java.io PrintWriter StringWriter)
           (java.time ZoneOffset)
           (java.time.format DateTimeFormatter)
           (java.util Date)))

(def ^:private ^DateTimeFormatter time-formatter
  (-> (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
      (.withZone ZoneOffset/UTC)))

(defn- stack-trace-lines [^Throwable t]
  (let [writer (StringWriter.)]
    (.printStackTrace t (PrintWriter. writer))
    (string/split-lines (str writer))))

(defn- json-safe
  "Kontekstin arvo sellaisenaan, jos se on yksinkertainen JSON-arvo, muuten merkkijonona.
  Näin lokitus ei kaadu arvoon, jota ei voi sarjallistaa."
  [value]
  (if (or (string? value) (number? value) (boolean? value))
    value
    (str value)))

(defn json-output-fn
  "Timbren :output-fn, joka muotoilee lokitapahtuman yhdeksi JSON-riviksi."
  [{:keys [level ?ns-str msg_ ?err instant context]}]
  (let [message (force msg_)
        fields  (array-map :time    (.format time-formatter (.toInstant ^Date instant))
                           :level   (string/upper-case (name level))
                           :logger  ?ns-str
                           :message (if (and ?err (string/blank? message))
                                      (str ?err)
                                      message))
        ; Konteksti ei saa korvata peruskenttiä. Tyhjät arvot jätetään pois (esim. slf4j-timbren
        ; jokaiseen SLF4J-lokiriviin lisäämä :marker nil).
        context (when (map? context)
                  (->> context
                       (remove (fn [[_ v]] (nil? v)))
                       (map (fn [[k v]] [(keyword (name k)) (json-safe v)]))
                       (remove (fn [[k _]] (or (contains? fields k) (= :stack_trace k))))))]
    (json/generate-string
      (cond-> (into fields context)
        ?err (assoc :stack_trace (stack-trace-lines ?err))))))

(defn configure-json-logging!
  "Vaihtaa Timbren lokirivien muotoilun JSONiksi. Appenderit säilyvät ennallaan (oletuksena stdout)."
  []
  (timbre/merge-config! {:output-fn json-output-fn}))

(defn log-operation
  "Lokittaa operaation valmistumismerkinnän CloudWatchin lokimetriikkaa varten. Operaation nimi
  kirjoitetaan viestin lisäksi juuritason kenttään logMetricsOperation, jota metriikkasuodatin käyttää."
  [operation]
  (timbre/with-context+ {:logMetricsOperation operation}
    (timbre/info (str "Operaatio " operation " valmis"))))
