(ns ataru.log.json-logging-spec
  (:require [ataru.log.json-logging :as json-logging]
            [cheshire.core :as json]
            [clojure.string :as string]
            [speclj.core :refer [describe it should should= should-be-nil should-not-contain tags]]
            [taoensso.timbre :as timbre])
  (:import (java.util Date)))

(defn- event [overrides]
  (merge {:level   :info
          :?ns-str "ataru.siirtotiedosto-app"
          :msg_    (delay "Ovara-ataru up")
          :instant (Date. 1765459701123)}
         overrides))

(defn- failing-step
  "Palauttaa poikkeuksen, jonka kutsupinossa on tämän nimiavaruuden funktio."
  []
  (try
    (throw (IllegalStateException. "kaatui"))
    (catch IllegalStateException e e)))

(defn- output->map [output]
  (json/parse-string output true))

(defn- log-lines
  "Ajaa funktion f niin, että Timbre kirjoittaa JSON-rivit palautettavaan listaan."
  [f]
  (let [lines (atom [])]
    (timbre/with-config (assoc timbre/default-config
                          :min-level :info
                          :output-fn json-logging/json-output-fn
                          :appenders {:capture {:enabled? true
                                                :fn       (fn [data] (swap! lines conj (force (:output_ data))))}})
      (f))
    @lines))

(describe "json-logging"
          (tags :unit)

          (it "formats a log event as a single JSON line with the shared fields"
              (let [output (json-logging/json-output-fn (event {}))]
                (should-not-contain "\n" output)
                (should= {:time    "2025-12-11T13:28:21.123Z"
                          :level   "INFO"
                          :logger  "ataru.siirtotiedosto-app"
                          :message "Ovara-ataru up"}
                         (output->map output))))

          (it "writes logging context as root level fields"
              (let [result (output->map (json-logging/json-output-fn
                                          (event {:context {:logMetricsOperation "OVARASIIRTOTIEDOSTOT"
                                                            "execution-id"       42
                                                            :other               {:a 1}
                                                            7                    "seven"
                                                            :marker              nil}})))]
                (should= "OVARASIIRTOTIEDOSTOT" (:logMetricsOperation result))
                (should= 42 (:execution-id result))
                (should= "seven" (get result (keyword "7")))
                (should= "{:a 1}" (:other result))
                (should-not-contain :marker result)))

          (it "does not let logging context override the base fields"
              (let [result (output->map (json-logging/json-output-fn
                                          (event {:context {:level "DEBUG" :message "overridden" :stack_trace "x"}})))]
                (should= "INFO" (:level result))
                (should= "Ovara-ataru up" (:message result))
                (should-be-nil (:stack_trace result))))

          (it "writes the stack trace of an error as an array of lines"
              (let [error  (RuntimeException. "Surprising fail" (IllegalStateException. "root cause"))
                    result (output->map (json-logging/json-output-fn
                                          (event {:level :error :msg_ (delay "Operation failed") :?err error})))]
                (should= "ERROR" (:level result))
                (should= "Operation failed" (:message result))
                (should= "java.lang.IllegalStateException: root cause" (first (:stack_trace result)))
                (should (some #(string/starts-with? % "at ") (:stack_trace result)))
                (should (not-any? #(re-find #"^\s" %) (:stack_trace result)))
                (should (some #(= "Wrapped by: java.lang.RuntimeException: Surprising fail" %)
                              (:stack_trace result)))))

          (it "writes Clojure frames with Clojure names and other frames as they are"
              (let [trace (:stack_trace (output->map (json-logging/json-output-fn
                                                       (event {:level :error
                                                               :?err  (failing-step)}))))]
                (should (some #(re-find #"^at ataru\.log\.json-logging-spec/failing-step \((.*/)?json_logging_spec\.clj:\d+\)$" %)
                              trace))
                (should (not-any? #(string/includes? % "json_logging_spec$") trace))
                (should (some #(re-find #"^at (java|clojure\.lang)\.[\w.$]+\(\w+\.java:\d+\)$" %) trace))
                (should= (dedupe trace) trace)))

          (it "truncates a long stack trace so that the line stays under the 16 kB limit of a log event"
              (let [frames (into-array StackTraceElement
                                       (map #(StackTraceElement. "some.long.package.name.SomeClass" (str "method" %) "SomeClass.java" %)
                                            (range 1000)))
                    root   (doto (IllegalStateException. "root cause") (.setStackTrace frames))
                    error  (doto (RuntimeException. "Surprising fail" root) (.setStackTrace frames))
                    output (json-logging/json-output-fn (event {:level :error :msg_ (delay "Operation failed") :?err error}))
                    result (output->map output)]
                (should (< (count (.getBytes ^String output "UTF-8")) 16000))
                (should= "java.lang.IllegalStateException: root cause" (first (:stack_trace result)))
                (should= "... (stack trace katkaistu)" (last (:stack_trace result)))))

          (it "uses the error as the message when there is no message"
              (let [result (output->map (json-logging/json-output-fn
                                          (event {:level :error :msg_ (delay "") :?err (RuntimeException. "Surprising fail")})))]
                (should= "java.lang.RuntimeException: Surprising fail" (:message result))))

          (it "writes the stack trace when an exception is logged as the first argument"
              (let [lines (log-lines #(timbre/error (RuntimeException. "Surprising fail") "Operation failed:" 42))]
                (should= 1 (count lines))
                (let [result (output->map (first lines))]
                  (should= "ERROR" (:level result))
                  (should= "Operation failed: 42" (:message result))
                  (should= "java.lang.RuntimeException: Surprising fail" (first (:stack_trace result)))
                  (should-not-contain "... (stack trace katkaistu)" (:stack_trace result)))))

          (it "logs the completion of an operation with the operation in logMetricsOperation"
              (let [lines (log-lines #(json-logging/log-operation "OVARASIIRTOTIEDOSTOT"))]
                (should= 1 (count lines))
                (let [result (output->map (first lines))]
                  (should= "INFO" (:level result))
                  (should= "Operaatio OVARASIIRTOTIEDOSTOT valmis" (:message result))
                  (should= "OVARASIIRTOTIEDOSTOT" (:logMetricsOperation result))))))
