(ns ataru.timbre-config-spec
  (:require [ataru.config.core]
            [ataru.timbre-config :as timbre-config]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as string]
            [speclj.core :refer [describe it should= tags]]
            [taoensso.timbre :as timbre])
  (:import (java.io File)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(defn- delete-recursively [path]
  (doseq [^File file (reverse (file-seq (io/file path)))]
    (.delete file)))

(defn- log-lines
  "Ajaa funktion f palvelun lokituskonfiguraatiolla ja palauttaa lokitiedostoon kirjoitetut rivit."
  [app-id file-prefix f]
  (let [log-dir  (str (Files/createTempDirectory "ataru-logs" (make-array FileAttribute 0)))
        original timbre/*config*]
    (try
      (with-redefs [ataru.config.core/config {:log {:virkailija-base-path log-dir
                                                    :hakija-base-path     log-dir}}]
        (timbre-config/configure-logging! app-id "testihost"))
      (f)
      (finally
        (timbre/set-config! original)))
    (try
      (->> (.listFiles (io/file log-dir))
           (filter #(string/starts-with? (.getName ^File %) file-prefix))
           (mapcat #(string/split-lines (slurp %)))
           (map #(json/parse-string % true))
           doall)
      (finally
        (delete-recursively log-dir)))))

(describe "timbre-config"
          (tags :unit)

          (it "writes the hakija application log as JSON lines"
              (let [[error info :as lines] (log-lines "ataru-hakija" "app_ataru-hakija_testihost"
                                                      (fn []
                                                        (timbre/error (RuntimeException. "kaatui") "Jotain meni vikaan")
                                                        (timbre/info "Kaikki hyvin")))]
                (should= 2 (count lines))
                (should= "ERROR" (:level error))
                (should= "ataru.timbre-config-spec" (:logger error))
                (should= "Jotain meni vikaan" (:message error))
                (should= "java.lang.RuntimeException: kaatui" (first (:stack_trace error)))
                (should= "INFO" (:level info))
                (should= "Kaikki hyvin" (:message info))))

          (it "writes the virkailija application log as JSON lines"
              (let [lines (log-lines "ataru-editori" "app_ataru-editori_testihost"
                                     (fn [] (timbre/info "Kaikki hyvin")))]
                (should= ["INFO"] (map :level lines))
                (should= ["Kaikki hyvin"] (map :message lines)))))
