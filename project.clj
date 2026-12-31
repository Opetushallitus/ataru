;; Riippuvuusperheiden versiot yhtenä totuutena. Leiningen ei tue Maven-BOM importia
;; (:scope "import"), joten artefaktit listataan eksplisiittisesti mutta versio jaetaan muuttujalla.
(def jackson-version "2.18.13")
(def netty-version "4.2.22.Final")
(def bouncycastle-version "1.87")
(def aws-sdk-version "2.40.5")     ; 2.40.6+ käyttää CloudWatchiin CBOR-protokollaa, jota LocalStack 3.x (cloudwatch_spec, dev) ei tue

(defproject ataru "0.1.0-SNAPSHOT"
  :managed-dependencies [[com.fasterxml.jackson.core/jackson-core ~jackson-version]
                         [com.fasterxml.jackson.core/jackson-databind ~jackson-version]
                         [com.fasterxml.jackson.core/jackson-annotations ~jackson-version]
                         [com.fasterxml.jackson.dataformat/jackson-dataformat-cbor ~jackson-version]
                         [com.fasterxml.jackson.dataformat/jackson-dataformat-smile ~jackson-version]
                         [com.github.fge/jackson-coreutils "1.8"]
                         [ring-middleware-format "0.7.5"]
                         ;; Eri kirjastot tuovat näistä eri versioita, joten versiot on lukittu.
                         [commons-io "2.22.0"]
                         [org.apache.commons/commons-compress "1.28.0"]
                         [org.apache.logging.log4j/log4j-api "2.26.1"]
                         [org.clojure/clojure "1.11.4"]
                         [org.clojure/data.json "1.1.0"]
                         [org.clojure/core.memoize "1.2.281"]
                         [org.clojure/clojurescript "1.11.132"]
                         [org.clojure/tools.reader "1.3.7"]
                         [com.cognitect/transit-clj "1.2.372"]
                         [org.apache.httpcomponents/httpcore "4.4.16"]
                         [org.apache.httpcomponents/httpasyncclient "4.1.5"]
                         ;; nippy 3.8.1 vaatii encore >= 3.161 (enc/threadlocal)
                         [com.taoensso/encore "3.169.1"]
                         [ring/ring-core "1.10.0"]
                         [ring/ring-codec "1.2.0"]
                         [com.google.code.gson/gson "2.15.0"]
                         [com.google.errorprone/error_prone_annotations "2.52.0"]
                         [com.google.code.findbugs/jsr305 "3.0.2"]
                         [potemkin "0.4.9"]
                         [org.slf4j/slf4j-api "2.0.20"]
                         [commons-codec "1.23.0"]
                         [commons-logging "1.4.0"]
                         ; transitive from compojure
                         [commons-fileupload "1.6.0"]
                         [riddley "0.2.2"]
                         [instaparse "1.5.2"]
                         [org.mozilla/rhino "1.7.15.1"]
                         [org.scala-lang/scala-library "2.12.21"]
                         [org.scala-lang.modules/scala-xml_2.12 "2.2.0"]
                         [net.java.dev.jna/jna "5.19.1"]
                         [opiskelijavalinnat-utils/java-cas "2.3.0-SNAPSHOT"]
                         ;; Carmine toisi mukanaan vanhan Nippyn ja sen haavoittuvan aircompressor-kirjaston.
                         [com.taoensso/nippy "3.8.1"]
                         [io.airlift/aircompressor "2.0.3"]
                         ;transitive from clj-util
                         [io.undertow/undertow-core "2.3.27.Final"]
                         [org.apache.commons/commons-lang3 "3.22.0"]
                         [org.jboss.threads/jboss-threads "3.5.1.Final"]
                         [org.jboss.xnio/xnio-api "3.8.17.Final"]
                         [org.jboss.xnio/xnio-nio "3.8.17.Final"]
                         [org.testcontainers/testcontainers "2.0.5"]
                         ;; dokumenttipalvelu tuo sts:n vanhempana, pidetään samassa versiossa muun AWS SDK:n kanssa
                         [software.amazon.awssdk/sts ~aws-sdk-version]
                         ;; clj-ring-db-cas-session toisi mukanaan vanhan buddy-coren ja sen haavoittuvan BouncyCastlen.
                         [buddy/buddy-core "1.12.0-430"]
                         [org.bouncycastle/bcprov-jdk18on ~bouncycastle-version]
                         [org.bouncycastle/bcpkix-jdk18on ~bouncycastle-version]
                         [org.bouncycastle/bcutil-jdk18on ~bouncycastle-version]]
  :dependencies [[org.clojure/clojure "1.11.4"]

                 ; clojurescript
                 [org.clojure/clojurescript "1.11.132" :exclusions [com.cognitect/transit-java]]
                 [reagent "1.2.0"]
                 [re-frame "1.4.7" :exclusions [org.clojure/tools.logging]]
                 [clj-commons/secretary "1.2.4"]
                 [com.andrewmcveigh/cljs-time "0.5.2"]
                 [com.lucasbradstreet/cljs-uuid-utils "1.0.2"]
                 [cljs-ajax "0.8.4"
                  :exclusions [commons-logging]]
                 [binaryage/devtools "1.0.7"]
                 [day8.re-frame/tracing "0.6.2"]
                 [day8.re-frame/re-frame-10x "1.9.10"]
                 [venantius/accountant "0.2.5"]
                 [com.cemerick/url "0.1.1"]
                 [cljsjs/react "18.3.1-1"]
                 [cljsjs/react-dom "18.3.1-1"]

                 ;clojure/clojurescript
                 [prismatic/schema "1.4.2"]
                 [com.taoensso/timbre "6.8.0"]
                 [timbre-ns-pattern-level "0.1.2"]
                 [org.clojure/core.match "1.1.1"]
                 [metosin/schema-tools "0.14.1"]
                 [dev.weavejester/medley "1.9.0"]
                 [markdown-clj "1.12.16"]

                 ;clojure
                 [com.rpl/specter "1.1.6"]
                 [compojure "1.7.2"
                  :exclusions [commons-io]]
                 [com.stuartsierra/component "1.2.0"]
                 [metosin/compojure-api "1.1.14"
                  :exclusions [commons-io]]
                 [aleph "0.9.13"
                  :exclusions [io.netty/netty-buffer
                               io.netty/netty-codec
                               io.netty/netty-codec-base
                               io.netty/netty-codec-compression
                               io.netty/netty-codec-dns
                               io.netty/netty-codec-http
                               io.netty/netty-codec-http2
                               io.netty/netty-codec-socks
                               io.netty/netty-common
                               io.netty/netty-handler
                               io.netty/netty-handler-proxy
                               io.netty/netty-resolver
                               io.netty/netty-resolver-dns
                               io.netty/netty-resolver-dns-native-macos
                               io.netty/netty-transport
                               io.netty/netty-transport-classes-epoll
                               io.netty/netty-transport-classes-kqueue
                               io.netty/netty-transport-native-epoll
                               io.netty/netty-transport-native-kqueue
                               io.netty/netty-transport-native-unix-common
                               org.clojure/tools.logging]]
                 ; pinning netty deps to same version because of conflicting transitive deps
                 ; Aleph käyttää Nettyn versiota 4.1, mutta java-cas ja async-http-client vaativat version 4.2.
                 ; Siksi kaikki Netty-kirjastot on lukittu samaan versioon (netty-version tiedoston alussa).
                 ; Aleph ei virallisesti tue Nettyn versiota 4.2, joten testaa HTTP-palvelin
                 ; (GET, stream, gzip, multipart, POST) aina, kun päivität Alephin tai Nettyn.
                 [io.netty/netty-buffer ~netty-version]
                 [io.netty/netty-codec ~netty-version]
                 [io.netty/netty-codec-base ~netty-version]
                 [io.netty/netty-codec-compression ~netty-version]
                 [io.netty/netty-codec-dns ~netty-version]
                 [io.netty/netty-codec-http ~netty-version]
                 [io.netty/netty-codec-http2 ~netty-version]
                 [io.netty/netty-codec-socks ~netty-version]
                 [io.netty/netty-common ~netty-version]
                 [io.netty/netty-handler ~netty-version]
                 [io.netty/netty-handler-proxy ~netty-version]
                 [io.netty/netty-resolver ~netty-version]
                 [io.netty/netty-resolver-dns ~netty-version]
                 [io.netty/netty-resolver-dns-native-macos ~netty-version]
                 [io.netty/netty-transport ~netty-version]
                 [io.netty/netty-transport-classes-epoll ~netty-version]
                 [io.netty/netty-transport-classes-kqueue ~netty-version]
                 [io.netty/netty-transport-native-epoll ~netty-version]
                 [io.netty/netty-transport-native-kqueue ~netty-version]
                 [io.netty/netty-transport-native-unix-common ~netty-version]
                 [fi.vm.sade/auditlogger "9.2.7-SNAPSHOT"]
                 [fi.vm.sade.java-utils/java-properties "0.1.0-SNAPSHOT"]
                 [clj-http "3.13.1" :exclusions [commons-io]]
                 [ring "1.11.0"
                  ;; ring toisi mukanaan Jettyn, jossa on haavoittuvuuksia. ataru käyttää Alephia eikä tarvitse Jettyä.
                  :exclusions [commons-io ring/ring-jetty-adapter]]
                 [opiskelijavalinnat-utils/clj-ring-db-cas-session "1.0.0-SNAPSHOT"]
                 [ring/ring-defaults "0.4.0"
                  :exclusions [commons-io]]
                 [ring/ring-json "0.5.1"
                  :exclusions [commons-io]]
                 [ring-ratelimit "0.2.3"]
                 [bk/ring-gzip "0.3.0"]
                 ;; 0.5.4: clj-ring-db-cas-session tuo tämän, ei pidetä 0.5.3:ssa
                 [yesql "0.5.4"]
                 [com.layerware/hugsql "0.5.3"]
                 ; Flyway 4 breaks our migrations
                 [org.flywaydb/flyway-core "3.2.1" :upgrade false]
                 [camel-snake-kebab "0.4.3"]
                 [environ "1.2.0"]
                 [org.clojure/core.async "1.9.865"]
                 [org.clojure/java.jdbc "0.7.12"]
                 ;; 4.0.0 breaking changes koskevat vain omia custom-plugineja (ataru käyttää vakioita).
                 ;; 4.0.1 korjaa nimenomaan EFM/EFM2:n non-RDS-URLeilla (localhost) -> lokaali/CI ok.
                 ;; db.clj lisää wrapperDialect=aurora-pg vain kun :server-name != "localhost" (= Aurora-ympäristöt).
                 [software.amazon.jdbc/aws-advanced-jdbc-wrapper "4.0.1"]
                 [org.postgresql/postgresql "42.7.15" :exclusions [org.checkerframework/checker-qual]]
                 [cheshire/cheshire "6.0.0"]
                 [selmer "1.12.70"]
                 [metosin/ring-http-response "0.9.5"
                  :exclusions [commons-io]]
                 [opiskelijavalinnat-utils/java-cas "2.3.0-SNAPSHOT"]
                 [org.asynchttpclient/async-http-client "3.0.15"]
                 [ring/ring-session-timeout "0.3.0"]
                 [org.apache.poi/poi-ooxml "5.5.1"]
                 [org.clojure/core.cache "1.2.999"]
                 [nrepl "1.0.0"]
                 [com.taoensso/carmine "3.4.1" :exclusions [io.aviso/pretty]]
                 [hikari-cp "3.1.0"]
                 [ring/ring-mock "0.4.0"]
                 [speclj "3.4.8"]
                 ;; 1.1.3: aleph -> malli tuo tämän, ei pidetä 1.1.1:ssä
                 [org.clojure/test.check "1.1.3"]
                 [com.googlecode.owasp-java-html-sanitizer/owasp-java-html-sanitizer "20260101.1" :exclusions [com.google.guava/guava]]
                 [software.amazon.awssdk/s3 ~aws-sdk-version]
                 [software.amazon.awssdk/sqs ~aws-sdk-version]
                 [software.amazon.awssdk/cloudwatch ~aws-sdk-version]
                 [com.github.ben-manes.caffeine/caffeine "3.3.1"]
                 [org.clojure/data.xml "0.0.8"]
                 [fi.vm.sade.dokumenttipalvelu/dokumenttipalvelu "6.15-SNAPSHOT"]
                 [opiskelijavalinnat-utils.viestinvalitys/kirjasto "1.2.6-SNAPSHOT"]
                 [com.thoughtworks.paranamer/paranamer "2.8.3"]
                 ; these two deps are for routing all other logging frameworks' output to timbre by first piping them to SLF4J and then timbre
                 [com.fzakaria/slf4j-timbre "0.4.1" :exclusions [io.aviso/pretty]]
                 [org.slf4j/log4j-over-slf4j "2.0.20"]   ;; Log4j 1.x
                 [org.apache.logging.log4j/log4j-to-slf4j "2.26.1"]  ;; Log4j 2.x
                 [com.google.guava/guava "33.8.0-jre"]
                 [msolli/proletarian "1.0.68-alpha"]
                 [jarohen/chime "0.3.3"]
                 [cronstar "1.0.2"]]

  :min-lein-version "2.5.3"

  :repositories [["github" {:url "https://maven.pkg.github.com/Opetushallitus/packages"
                            :username "private-token"
                            :password :env/GITHUB_TOKEN}]]

  :source-paths ["src/clj" "src/cljc"]
  :test-paths ["spec"]
  :resource-paths ["src/sql" "resources"]
  :uberjar-name "ataru.jar"
  :jvm-opts ^:replace ["-Xmx8g"]

  :plugins [[lein-cljsbuild "1.1.8"]
            [lein-figwheel "0.5.20"]
            [lein-ancient "0.7.0"]
            [lein-environ "1.2.0"]
            [lein-resource "17.06.1"]
            [speclj "3.4.8"]]

  :clean-targets ^{:protect false} ["resources/public/js/compiled"
                                    "resources/public/css"
                                    "target"
                                    "target-virkailija"
                                    "target-hakija"
                                    "test/js"
                                    "resources/public/js/test"
                                    "out"]

  :auto-clean false

  :figwheel {:css-dirs ["resources/public/css"]
             :repl     false
             :readline false
             :hawk-options {:watcher :polling}}

  :main ataru.core

  :aot [ataru.db.migrations]

  :cljsbuild {:builds [{:id           "virkailija-dev"
                        :source-paths ["src/cljs" "src/cljc"]
                        :figwheel     {:on-jsload "ataru.virkailija.core/mount-root"}
                        :compiler     {:main                 "ataru.virkailija.core"
                                       :preloads             [devtools.preload day8.re-frame-10x.preload.react-18]
                                       :output-to            "resources/public/js/compiled/virkailija-app.js"
                                       :output-dir           "resources/public/js/compiled/virkailija-out"
                                       :asset-path           "/lomake-editori/js/compiled/virkailija-out"
                                       :parallel-build       true
                                       :optimizations        :none
                                       :source-map-timestamp true
                                       :closure-defines      {"re_frame.trace.trace_enabled_QMARK_" true}}}

                       {:id           "hakija-dev"
                        :source-paths ["src/cljs" "src/cljc"]
                        :figwheel     {:on-jsload "ataru.hakija.core/mount-root"}
                        :compiler     {:main                 "ataru.hakija.core" 
                                       :preloads             [devtools.preload day8.re-frame-10x.preload.react-18]
                                       :output-to            "resources/public/js/compiled/hakija-app.js"
                                       :output-dir           "resources/public/js/compiled/hakija-out"
                                       :asset-path           "/hakemus/js/compiled/hakija-out"
                                       :parallel-build       true
                                       :optimizations        :none
                                       :source-map-timestamp true
                                       :closure-defines      {"re_frame.trace.trace_enabled_QMARK_" true}}}

                       {:id           "virkailija-cypress"
                        :source-paths ["src/cljs" "src/cljc"]
                        :figwheel     {:on-jsload "ataru.virkailija.core/mount-root"}
                        :compiler     {:main                 "ataru.virkailija.core"
                                       :preloads             [devtools.preload]
                                       :output-to            "resources/public/js/compiled/virkailija-cypress-app.js"
                                       :output-dir           "resources/public/js/compiled/virkailija-cypress-out"
                                       :asset-path           "/lomake-editori/js/compiled/virkailija-cypress-out"
                                       :parallel-build       true
                                       :optimizations        :none}}

                       {:id           "hakija-cypress"
                        :source-paths ["src/cljs" "src/cljc"]
                        :figwheel     {:on-jsload "ataru.hakija.core/mount-root"}
                        :compiler     {:main                 "ataru.hakija.core"
                                       :preloads             [devtools.preload]
                                       :output-to            "resources/public/js/compiled/hakija-cypress-app.js"
                                       :output-dir           "resources/public/js/compiled/hakija-cypress-out"
                                       :asset-path           "/hakemus/js/compiled/hakija-cypress-out"
                                       :parallel-build       true
                                       :optimizations        :none}}

                       {:id           "virkailija-cypress-ci"
                        :source-paths ["src/cljs" "src/cljc"]
                        :compiler     {:main                 "ataru.virkailija.core"
                                       :output-to            "resources/public/js/compiled/virkailija-cypress-ci-app.js"
                                       :output-dir           "resources/public/js/compiled/virkailija-cypress-ci-out"
                                       :externs              ["resources/virkailija-externs.js"]
                                       :parallel-build       true
                                       :optimizations        :advanced}}

                       {:id           "hakija-cypress-ci"
                        :source-paths ["src/cljs" "src/cljc"]
                        :compiler     {:main                 "ataru.hakija.core"
                                       :output-to            "resources/public/js/compiled/hakija-cypress-ci-app.js"
                                       :output-dir           "resources/public/js/compiled/hakija-cypress-ci-out"
                                       :externs              ["resources/hakija-externs.js"]
                                       :parallel-build       true
                                       :optimizations        :advanced}}

                       {:id           "test"
                        :source-paths ["src/cljs" "test/cljs/unit" "src/cljc" "test/cljc/unit"]
                        :compiler     {:output-to     "resources/public/js/test/test.js"
                                       :output-dir    "resources/public/js/test/out"
                                       :asset-path    "out"
                                       :main          "ataru.unit-runner"
                                       :parallel-build       true
                                       :process-shim  false
                                       :optimizations :none}}

                       {:id           "virkailija-min"
                        :jar          true
                        :source-paths ["src/cljs" "src/cljc"]
                        :compiler     {:main                 "ataru.virkailija.core"
                                       :output-to            "resources/public/js/compiled/virkailija-app.js"
                                       :output-dir           "resources/public/js/compiled/virkailija-app-out"
                                       :externs              ["resources/virkailija-externs.js"]
                                       :parallel-build       true
                                       :optimizations        :advanced
                                       :closure-defines      {goog.DEBUG false}
                                       :source-map           "resources/public/js/compiled/virkailija-app.js.map"
                                       :source-map-timestamp true
                                       :pretty-print         false}}

                       {:id           "hakija-min"
                        :jar          true
                        :source-paths ["src/cljs" "src/cljc"]
                        :compiler     {:main                 "ataru.hakija.core"
                                       :output-to            "resources/public/js/compiled/hakija-app.js"
                                       :output-dir           "resources/public/js/compiled/hakija-app-out"
                                       :externs              ["resources/hakija-externs.js"]
                                       :parallel-build       true
                                       :optimizations        :advanced
                                       :closure-defines      {goog.DEBUG false}
                                       :source-map           "resources/public/js/compiled/hakija-app.js.map"
                                       :source-map-timestamp true
                                       :pretty-print         false}}]}

  :repl-options {:nrepl-middleware [cider.piggieback/wrap-cljs-repl]
                 :init             (set! *print-length* 50)
                 :init-ns          user}

  :resource {:resource-paths ["templates"]
             :target-path    "resources/public"
             :update         false                          ;; if true only process files with src newer than dest
             :extra-values   {:version   "0.1.0-SNAPSHOT"
                              :buildTime ~(.format
                                           (java.text.SimpleDateFormat. "yyyy-MM-dd'T'HH:mm:ssZZZ")
                                           (java.util.Date.))
                              :branch    ~(System/getenv "CI_BRANCH")
                              :commit    ~(System/getenv "CI_COMMIT")}
             :silent         false}

  :profiles {:dev            {:dependencies   [[cider/piggieback "0.5.3"]
                                               [org.clojure/data.csv "1.1.1"]
                                               [figwheel-sidecar "0.5.20"
                                                :exclusions [commons-io]]
                                               [snipsnap "0.2.0" :exclusions [org.clojure/clojure]]
                                               [reloaded.repl "0.2.4" :exclusions [org.clojure/tools.namespace]]
                                               [org.clojure/tools.namespace "1.5.1"]
                                               [criterium "0.4.6"]
                                               [com.gfredericks/debug-repl "0.0.12"]
                                               [org.testcontainers/testcontainers "2.0.5"]
                                               [clj-test-containers "0.7.4"]]
                              :plugins        [[lein-cljfmt "0.6.8"]
                                               [lein-kibit "0.1.11"]]
                              :source-paths   ["dev/clj" "test/cljc/unit" "spec"]
                              :resource-paths ["dev-resources"]
                              :env            {:dev? "true"
                                               :aws-access-key "localhost"
                                               :aws-secret-key "localhost"}}

             :test           {:dependencies   [[cider/piggieback "0.5.3"]
                                               [org.clojure/data.csv "1.1.1"]
                                               [figwheel-sidecar "0.5.20"]
                                               [snipsnap "0.2.0" :exclusions [org.clojure/clojure]]
                                               [reloaded.repl "0.2.4" :exclusions [org.clojure/tools.namespace]]
                                               [org.clojure/tools.namespace "1.5.1"]
                                               [criterium "0.4.6"]
                                               [com.gfredericks/debug-repl "0.0.12"]
                                               [org.testcontainers/testcontainers "2.0.5"]
                                               [clj-test-containers "0.7.4"]]
                              :source-paths   ["dev/clj" "test/cljc/unit" "spec"]
                              :resource-paths ["dev-resources"]
                              :env            {:dev? "true"
                                               :config "config/test.edn"}
                              :jvm-opts       ^:replace ["-Durl.valinta-tulos-service.baseUrl=http://localhost:8097"]}
             :figwheel {:nrepl-port  3334
                        :server-port 3449
                        :hawk-options {:watcher :polling}}

             :virkailija-cypress        {:env {:dev? "true"}
                                         :target-path "target/target-cypess-virkailija"}

             :hakija-cypress        {:env {:dev? "true"}
                                     :target-path "target/target-cypess-hakija"}

             :virkailija-dev-opts {:target-path "target-virkailija"
                                   :jvm-opts    ^:replace ["-Duser.home=."
                                                           "-XX:MaxJavaStackTraceDepth=10"
                                                           "-Dclojure.main.report=stderr"]}

             :hakija-dev-opts     {:target-path "target-hakija"
                                   :jvm-opts    ^:replace ["-Duser.home=."
                                                           "-XX:MaxJavaStackTraceDepth=10"]}

             :virkailija-dev [:dev :virkailija-dev-opts]

             :hakija-dev     [:dev :hakija-dev-opts]
             :uberjar        {:aot            :all
                              :resource-paths ["resources"]
                              ; ClojureScript on jo käännetty, joten Closure-kääntäjää ei tarvita tuotannossa.
                              ; Sen jar sisältää myös vanhan Guavan, joka syrjäyttäisi uudemman.
                              :exclusions     [com.google.javascript/closure-compiler-unshaded]}

             :ataru-main {:main ataru.core
                          :target-path "ataru"
                          :source-paths ["src/clj" "src/cljc"]
                          :test-paths ["spec"]
                          :uberjar-name "ataru.jar"}

             :ovara {:main ataru.siirtotiedosto-app
                     :target-path "ataru"
                     :source-paths ["src/clj" "src/cljc"]
                     :test-paths ["spec"]
                     :env            {:config "config/siirtotiedostoapp-dev.edn"}
                     :uberjar-name "ovara-ataru.jar"}}

             :opintopolku-local {:local-repo "/m2-home/.m2/repository"}
             :opintopolku-local-virkailija {:figwheel {:server-ip "ataru-figwheel-virkailija.kehittajan-oma-kone.testiopintopolku.fi"
                                                       :server-port 3449
                                                       :repl false}}
             :opintopolku-local-hakija {:figwheel {:server-ip "ataru-figwheel-hakija.kehittajan-oma-kone.testiopintopolku.fi"
                                                   :server-port 3450
                                                   :repl false}}

  :aliases {"virkailija-dev"      ["with-profile" "virkailija-dev" "run" "virkailija"]
            "hakija-dev"          ["with-profile" "hakija-dev" "run" "hakija"]
            "start-figwheel-dev"     ["with-profile" "figwheel" "figwheel" "virkailija-dev" "hakija-dev"]
            "start-figwheel-cypress" ["with-profile" "figwheel" "figwheel" "virkailija-cypress" "hakija-cypress"]
            "export-locales"      ["with-profile" "dev" "run" "-m" "ataru.scripts.export-locales"]
            "anonymize-data"      ["with-profile" "dev" "run" "-m" "ataru.anonymizer.core/anonymize-data"]
            "db-schema"           ["with-profile" "dev" "run" "-m" "ataru.scripts.generate-schema-diagram"]
            "generate-secrets"    ["with-profile" "dev" "run" "-m" "ataru.util.secrets-generator"]})
