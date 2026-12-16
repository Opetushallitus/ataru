(ns ataru.timbre-config
  (:require [taoensso.timbre :as timbre]
            [taoensso.timbre.appenders.community.rolling :refer [rolling-appender]]
            [timbre-ns-pattern-level]
            [ataru.config.core :refer [config]]
            [ataru.log.json-logging :as json-logging]))

(defn configure-logging!
  "Palvelun (hakija tai virkailija) sovellusloki: päivittäin vaihtuva lokitiedosto, josta loki viedään
  CloudWatchiin. Rivit kirjoitetaan JSON-muodossa (ataru.log.json-logging), yksi olio per rivi."
  [app-id hostname]
  (timbre/merge-config!
    {:appenders
                     {:standard-out     {:enabled? false}
                      :println          nil
                      :file-appender
                      (rolling-appender
                       {:path    (str (case app-id
                                        "ataru-editori"
                                        (str (-> config :log :virkailija-base-path)
                                             "/app_ataru-editori")
                                        "ataru-hakija"
                                        (str (-> config :log :hakija-base-path)
                                             "/app_ataru-hakija"))
                                      (when hostname (str "_" hostname)))
                         :pattern :daily})}
     :middleware     [(timbre-ns-pattern-level/middleware {"com.zaxxer.hikari.HikariConfig" :debug
                                                           :all                             :info})]
     :output-fn      json-logging/json-output-fn}))
