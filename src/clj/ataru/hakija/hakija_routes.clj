(ns ataru.hakija.hakija-routes
  (:require [ataru.log.audit-log :as audit-log]
            [ataru.middleware.cache-control :as cache-control]
            [clj-ring-db-session.session.session-client :as session-client]
            [ataru.applications.application-store :as application-store]
            [ataru.forms.form-store :as form-store]
            [ataru.hakija.hakija-form-service :as form-service]
            [ataru.hakija.hakija-application-service :as hakija-application-service]
            [ataru.files.file-store :as file-store]
            [ataru.koodisto.koodisto :as koodisto]
            [ataru.schema.form-schema :as ataru-schema]
            [ataru.schema.koski-tutkinnot-schema :as koski-schema]
            [ataru.hakija.form-role :as form-role]
            [ataru.util.client-error :as client-error]
            [ataru.log.access-logging :as access-logging]
            [ataru.log.timbre-access-logging :as timbre-access-logging]
            [clojure.core.match :refer [match]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [com.stuartsierra.component :as component]
            [ataru.selection-limit.selection-limit-service :as selection-limit]
            [compojure.api.exception :as ex]
            [compojure.api.sweet :as api]
            [ring.swagger.upload]
            [compojure.route :as route]
            [environ.core :refer [env]]
            [ring.middleware.gzip :refer [wrap-gzip]]
            [ring.middleware.cookies :as cook]
            [ring.util.http-response :as response]
            [schema.core :as s]
            [selmer.parser :as selmer]
            [cheshire.core :as json]
            [ataru.config.core :refer [config]]
            [ataru.palaute.palaute-client :as palaute-client]
            [ataru.test-utils :refer [get-latest-application-secret
                                      alter-application-to-hakuaikaloppu-for-secret
                                      register-test-haku! unregister-test-haku!
                                      register-test-hakukohde! unregister-test-hakukohde!]]
            [ataru.hakija.resumable-file-transfer :as resumable-file]
            [ataru.hakija.signed-direct-upload :as signed-upload]
            [ataru.temp-file-storage.temp-file-store :as temp-file-store]
            [taoensso.timbre :as log]
            [ataru.middleware.filename-normalizer-middleware :as normalizer]
            [ataru.util.http-util :as http]
            [ataru.cas-oppija.cas-oppija-session-store :as oss]
            [ataru.cas-oppija.cas-oppija-utils :as cas-oppija-utils]
            [ataru.feature-config :as fc]
            [ataru.virkailija.authentication.virkailija-session-handoff :as handoff]
            [ring.util.codec :as codec]
            [ataru.koski.koski-service :as koski]
            [ataru.koski.koski-json-parser :refer [parse-koski-tutkinnot]])
  (:import [java.util UUID]))

(def ^:private cache-fingerprint (System/currentTimeMillis))

(defn- get-application
  [form-by-id-cache
   koodisto-cache
   ohjausparametrit-service
   application-service
   organization-service
   tarjonta-service
   hakukohderyhma-settings-cache
   audit-logger
   session
   secret
   liiteri-cas-client
   koski-service
   attachment-deadline-service
   & [oppija-oid]]
  (let [[application-form-and-person secret-expired? lang-override inactivated? virkailija-oid]
        (hakija-application-service/get-latest-application-by-secret form-by-id-cache
                                                                     koodisto-cache
                                                                     ohjausparametrit-service
                                                                     application-service
                                                                     organization-service
                                                                     tarjonta-service
                                                                     hakukohderyhma-settings-cache
                                                                     secret
                                                                     liiteri-cas-client
                                                                     koski-service
                                                                     attachment-deadline-service)]
    (cond inactivated?
          (response/bad-request {:code :inactivated :error "Inactivated" :lang lang-override})

          (some? application-form-and-person)
          (let [application (:application application-form-and-person)]
            (audit-log/log audit-logger
                           {:new       application
                            :operation audit-log/operation-read
                            :session   session
                            :id        {:applicationOid (:key application)}
                            :oid       (or virkailija-oid oppija-oid)})
            (response/ok application-form-and-person))

          secret-expired?
          (response/unauthorized {:code :secret-expired
                                  :lang lang-override})
          (:virkailija secret)
          (response/bad-request {:code  :secret-expired
                                 :error "Invalid virkailija secret"})

          :else
          (response/not-found {:error "No application found"}))))

(defn- handle-client-error [error-details]
  (client-error/log-client-error error-details)
  (response/ok {}))

(defn- is-dev-env?
  []
  (boolean (:dev? env)))

(declare fake-strong-oppija-session-data)
(declare render-application)

; Jokainen siirto saa oman sidontaevästeensä, jotta samanaikaiset siirrot eivät kumoa toisiaan.
(def ^:private virkailija-binding-cookie-prefix "virkailija-binding-")
(def ^:private virkailija-session-cookie "virkailija-session")

(declare user-agent)

(defn- read-virkailija-session
  "Virkailijan istunto hakemuspalvelun istuntoevästeen perusteella, jos se on yhä voimassa, pyyntö tulee
   samasta selaimesta ja istunto on siirretty johonkin sallituista käyttötarkoituksista juuri tälle kohteelle.
   Lipun :virkailija-session-edit kytkeminen pois päättää myös jo siirretyt istunnot."
  [request allowed-purposes target]
  (when (fc/feature-enabled? :virkailija-session-edit)
    (handoff/virkailija-session-for-hakija-session
      (get-in request [:cookies virkailija-session-cookie :value])
      (user-agent request)
      allowed-purposes
      target)))

(defn- virkailija-session-cookie-path
  "Istuntoevästeen polku: eväste lähetetään vain siirron kohteen rajapintoihin, joten virkailija voi pitää
   useita hakemuksia auki rinnakkain eri välilehdissä, ja kukin istunto kelpaa vain omaan kohteeseensa."
  [purpose target]
  (str "/hakemus/api/virkailija/"
       (case purpose
         ("modify" "rewrite") "application/"
         "create-haku"        "haku/"
         "create-form"        "form/")
       (codec/url-encode target)))

(defn- matching-binding-cookie
  "Selaimen sidontaeväste, jonka tiiviste vastaa siirtotunnistetta."
  [request binding-hash]
  (->> (:cookies request)
       (filter (fn [[cookie-name {:keys [value]}]]
                 (and (str/starts-with? cookie-name virkailija-binding-cookie-prefix)
                      (not (str/blank? value))
                      (= binding-hash (handoff/binding-hash value)))))
       ffirst))

(defn- virkailija-session-edit
  "Hakemukselle välitettävä virkailijan tieto: oid, uudelleenkirjoitus ja muokkausoikeuden organisaatiot.
   Istuntoa itseään ei välitetä, koska tieto päätyy auditlokiin."
  [virkailija-session rewrite?]
  {:oid           (get-in virkailija-session [:identity :oid])
   :rewrite?      (boolean rewrite?)
   :organizations (handoff/edit-organizations-json virkailija-session)})

(defn- virkailija-handoff-target-url
  "Sivu, jolle virkailija ohjataan, kun istunto on siirretty hakemuspalveluun."
  [purpose target lang]
  (let [lang-param (when (contains? #{"fi" "sv" "en"} lang) (str "lang=" lang))]
    (str "/hakemus/virkailija/"
         (case purpose
           "modify"      (str "application/" (codec/url-encode target) (when lang-param (str "?" lang-param)))
           "rewrite"     (str "application/" (codec/url-encode target) "?rewrite=true" (when lang-param (str "&" lang-param)))
           "create-haku" (str "haku/" (codec/url-encode target) (when lang-param (str "?" lang-param)))
           "create-form" (str "form/" (codec/url-encode target) (when lang-param (str "?" lang-param)))))))

(defn- user-agent [request]
  (get-in request [:headers "user-agent"]))

(defn- read-oppija-session
  "Oppijan istunto evästeen perusteella. Istunto kelpaa vain samassa selaimessa, jossa kirjauduttiin."
  [request]
  (some-> (get-in request [:cookies "oppija-session" :value])
          (oss/read-session (user-agent request))))

(defn- oppija-application-access
  "Saako oppijan istunto käyttää hakemusta: :allowed, :denied tai :unavailable, jos omistajuutta ei voitu
   tarkistaa (esim. oppijanumerorekisteri ei vastaa). Torjuttu yritys kirjataan auditlokiin."
  [person-service audit-logger oppija-session application-key]
  (try
    (if (hakija-application-service/application-belongs-to-oppija? person-service oppija-session application-key)
      :allowed
      (do (log/warn "Oppija session has no access to application" application-key)
          (audit-log/log audit-logger
                         {:new       {:denied "Oppija session has no access to application"}
                          :operation audit-log/operation-failed
                          :session   nil
                          :oid       (get-in oppija-session [:data :person-oid])
                          :id        {:applicationOid application-key}})
          :denied))
    (catch Exception e
      (log/error e "Could not check access of oppija session to application" application-key)
      :unavailable)))

(defn- hakeminen-tunnistautuneena-enabled?
  "Oppijan istunnon käyttö hakemuspalvelussa (hakeminen ja hakemuksen muokkaus tunnistautuneena)."
  []
  (fc/feature-enabled? :hakeminen-tunnistautuneena))

(defn- oppija-session-cookie [session-key]
  {:value     session-key
   :path      "/hakemus"
   :http-only true
   :secure    true
   :same-site :lax})

(api/defroutes test-routes
  (api/undocumented
    ; Älä käytä latest-application-secret-rajapintaa testeissä, koska se on hauras, jos ajetaan
    ; monta testiä samanaikaisesti. Käytä application-secret-by-id-rajapintaa, joka hakee salaisuuden hakemuksen id:llä.
    ; TODO: Poista latest-application-secret, kunhan kaikki testit on siirretty käyttämään application-secret-by-id:a.
    (api/GET "/latest-application-secret" []
      (if (is-dev-env?)
        (get-latest-application-secret)
        (response/not-found "Not found")))
    (api/GET "/application-secret-by-id/:id" [id]
      (if (is-dev-env?)
        (if-let [secret (:secret (application-store/get-application (Long/parseLong id)))]
          secret
          (response/not-found "Not found"))
        (response/not-found "Not found")))
    (api/POST "/fake-strong-auth-session" [:as request]
      :query-params [{person-oid :- s/Str nil}
                     {home-town :- s/Str nil}]
      (if (is-dev-env?)
        (let [new-session-key (oss/generate-new-random-key)]
          (oss/persist-session! new-session-key "fake-strong-auth"
                                (cond-> (fake-strong-oppija-session-data)
                                  (some? person-oid) (assoc :person-oid person-oid)
                                  (some? home-town) (assoc-in [:fields :home-town :value] home-town))
                                (user-agent request))
          (-> (response/ok {:session-key new-session-key})
              (update :cookies (fn [cookies]
                                 (assoc cookies :oppija-session (oppija-session-cookie new-session-key))))))
        (response/not-found "Not found")))
    (api/GET "/alter-application-to-hakuaikaloppu-for-secret/:secret" [secret]
      (if (is-dev-env?)
        (do (alter-application-to-hakuaikaloppu-for-secret secret)
            (response/ok {}))
        (response/not-found "Not found")))
    ; Antaa testien rekisteröidä ajonaikaisesti oman, testikohtaisen hakunsa
    ; mock-tarjontapalveluun sen sijaan, että ne jakaisivat staattista,
    ; kaikille testeille yhteistä testidataa (mock_tarjonta_service.clj).
    ; Näin esim. eri Playwright-tiedostot voivat käyttää omaa hakuaan
    ; törmäämättä toistensa siivoustoimenpiteisiin, kun tiedostot ajetaan
    ; rinnakkain eri workereissa.
    (api/POST "/test/tarjonta/haku" []
      :body [haku {:oid s/Str
                   :ataruLomakeAvain s/Str
                   :hakukohdeOids [s/Str]
                   (s/optional-key :usePriority) s/Bool
                   (s/optional-key :kohdejoukkoUri) s/Str
                   (s/optional-key :kohdejoukonTarkenne) s/Str
                   (s/optional-key :hakutapaUri) s/Str
                   (s/optional-key :maksullinenKkHaku) s/Bool}]
      (if (is-dev-env?)
        (do (register-test-haku! haku)
            (response/ok {}))
        (response/not-found "Not found")))
    (api/DELETE "/test/tarjonta/haku/:oid" [oid]
      (if (is-dev-env?)
        (do (unregister-test-haku! oid)
            (response/ok {}))
        (response/not-found "Not found")))
    ; Antaa testien muuttaa ajonaikaisesti olemassa olevan hakukohteen
    ; kenttiä (esim. :hakuOid osoittamaan testin omaan, edellä
    ; rekisteröityyn hakuun), kun testi navigoi hakukohteen kautta (esim.
    ; /hakemus/hakukohde/:oid) sen sijaan, että se käyttäisi hakua suoraan.
    (api/POST "/test/tarjonta/hakukohde" []
      :body [hakukohde-muutos {:oid s/Str
                               (s/optional-key :hakuOid) s/Str
                               (s/optional-key :hakukohteenNimet) {s/Keyword s/Str}}]
      (if (is-dev-env?)
        (do (register-test-hakukohde! hakukohde-muutos)
            (response/ok {}))
        (response/not-found "Not found")))
    (api/DELETE "/test/tarjonta/hakukohde/:oid" [oid]
      (if (is-dev-env?)
        (do (unregister-test-hakukohde! oid)
            (response/ok {}))
        (response/not-found "Not found")))))

(api/defroutes james-routes
  (api/undocumented
    (api/GET "/favicon.ico" []
      (-> "public/images/james.jpg" io/resource))))

(defn- not-blank? [x]
  (not (clojure.string/blank? x)))


(defn- fake-strong-oppija-session-data []
  {:person-oid "1.2.246.562.24.73833272757"
   :eidas-id nil
   :auth-type :strong
   :finnish-citizen true
   :display-name "Vahvasti Tunnistautunut"
   :fields {:address {:value nil :locked false}
            :have-finnish-ssn {:value "true" :locked true}
            :email {:value nil :locked false}
            :preferred-name {:value "Vahvasti" :locked true}
            :last-name {:value "Tunnistautunut" :locked true}
            :country-of-residence {:value "246" :locked false}
            :ssn {:value "210281-9988" :locked true}
            :first-name {:value "Vahvasti" :locked true}
            :birth-date {:value nil :locked false}
            :postal-code {:value nil :locked false}
            :home-town {:value "853" :locked true}}})

(defn- virkailija-handoff-failed
  "Virhesivu, kun siirtotunnisteen lunastus epäonnistuu. Jos tunniste löytyi, epäonnistuminen kirjataan
   auditlokiin tunnisteen virkailijan nimissä (tunnistetta itseään ei kirjata)."
  [audit-logger handoff reason]
  (log/warn "Virkailijan istunnon siirto hakemuspalveluun epäonnistui:" reason)
  (when (some? handoff)
    (audit-log/log audit-logger
                   {:new       {:purpose (:purpose handoff) :target (:target handoff) :reason reason}
                    :operation audit-log/operation-failed
                    :session   nil
                    :oid       (:virkailija_oid handoff)
                    :id        {:virkailija-handoff (:target handoff)}}))
  (-> (response/forbidden "<h1>Virkailijan tunnistautuminen epäonnistui. Avaa hakemus uudelleen virkailijan näkymästä.</h1>")
      (response/content-type "text/html; charset=utf-8")))

(defn hakija-auth-routes [{:keys [audit-logger]}]
  (api/context "/auth" []
    :tags ["hakija-auth-api"]
    ; Virkailijan istunnon siirto hakemuspalveluun selainsidonnalla (ks. virkailija-session-handoff).
    ; 1. vaihe: sidontaeväste selaimeen ja ohjaus virkailijan sovellukseen evästeen tiivisteen kanssa.
    (api/undocumented
      (api/GET "/virkailija/start" []
        :query-params [purpose :- s/Str
                       target :- s/Str
                       {lang :- s/Str nil}]
        (if (and (fc/feature-enabled? :virkailija-session-edit)
                 (contains? handoff/purposes purpose))
          (let [binding-value (handoff/new-binding-value)
                cookie-name   (str virkailija-binding-cookie-prefix (subs (handoff/binding-hash binding-value) 0 12))]
            (-> (response/found
                  (str (-> config :public-config :virkailija :service_url)
                       "virkailija-handoff?"
                       (codec/form-encode (cond-> {:purpose      purpose
                                                   :target       target
                                                   :binding-hash (handoff/binding-hash binding-value)}
                                            (some? lang) (assoc :lang lang)))))
                (assoc-in [:cookies cookie-name]
                          {:value     binding-value
                           :path      "/hakemus/auth/virkailija"
                           :http-only true
                           :secure    true
                           :same-site :lax
                           :max-age   300})))
          (response/not-found)))
      ; 3. vaihe: tunnisteen lunastus vain samassa selaimessa, jossa sidontaeväste on.
      (api/GET "/virkailija" [:as request]
        :query-params [token :- s/Str
                       {lang :- s/Str nil}]
        (let [handoff            (when (fc/feature-enabled? :virkailija-session-edit)
                                   (handoff/consume-handoff-token! token))
              binding-cookie     (some->> handoff :binding_hash (matching-binding-cookie request))
              virkailija-session (some-> handoff :session_key handoff/read-virkailija-session)]
          (cond
            (nil? handoff)
            (virkailija-handoff-failed audit-logger nil "tunniste puuttuu, on käytetty tai vanhentunut")

            (nil? binding-cookie)
            (virkailija-handoff-failed audit-logger handoff "sidontaeväste puuttuu tai ei vastaa tunnistetta")

            (nil? virkailija-session)
            (virkailija-handoff-failed audit-logger handoff "virkailijan istunto ei ole voimassa")

            (not= (:virkailija_oid handoff) (get-in virkailija-session [:identity :oid]))
            (virkailija-handoff-failed audit-logger handoff "tunnisteen virkailija ei vastaa istuntoa")

            (or (str/blank? (user-agent request))
                (not= (:user-agent virkailija-session) (user-agent request)))
            (virkailija-handoff-failed audit-logger handoff "selain ei vastaa virkailijan istuntoa")

            :else
            (let [hakija-session-key (handoff/create-hakija-session! virkailija-session
                                                                     (user-agent request)
                                                                     (:purpose handoff)
                                                                     (:target handoff))]
              (audit-log/log audit-logger
                             {:new       {:purpose (:purpose handoff) :target (:target handoff)}
                              :operation audit-log/operation-login
                              :session   (:session request)
                              :oid       (:virkailija_oid handoff)
                              :id        {:virkailija-handoff (:target handoff)}})
              (-> (response/found (virkailija-handoff-target-url (:purpose handoff) (:target handoff) lang))
                  (assoc :cookies {virkailija-session-cookie {:value     hakija-session-key
                                                              :path      (virkailija-session-cookie-path
                                                                           (:purpose handoff) (:target handoff))
                                                              :http-only true
                                                              :secure    true
                                                              :same-site :strict
                                                              :max-age   (* 3600 handoff/max-session-age-hours)}
                                   binding-cookie            {:value   ""
                                                              :path    "/hakemus/auth/virkailija"
                                                              :max-age 0}})))))))
    ; Hakemuksen avaus oppijan sessiolla (esim. Oma Opintopolusta). Jos sessiota ei ole, ohjataan
    ; CAS-oppija-kirjautumiseen, joka kertakirjautumisen ansiosta ei yleensä vaadi uutta tunnistautumista.
    (api/undocumented
      (api/GET "/application/:application-key" [:as request]
        :path-params [application-key :- s/Str]
        :query-params [{lang :- s/Str nil}]
        (cond (or (not (hakeminen-tunnistautuneena-enabled?))
                  (not (re-matches #"[0-9A-Za-z.\-]+" application-key)))
              (response/not-found "<h1>Page not found</h1>")

              (:logged-in (read-oppija-session request))
              (-> (response/ok (render-application lang))
                  (response/content-type "text/html; charset=utf-8"))

              :else
              (response/found
                (str (-> config :public-config :applicant :service_url)
                     "/hakemus/auth/oppija?lang=" (if (contains? #{"fi" "sv" "en"} lang) lang "fi")
                     "&target=" (-> config :public-config :applicant :service_url)
                     "/hakemus/auth/application/" application-key)))))
    (api/GET "/oppija" [:as request]
      :query-params [{ticket :- s/Str nil}
                     {target :- s/Str nil}
                     {lang :- s/Str nil}]
      (log/info "login with lang" lang ",ticket" ticket ". Redirect-to" target)
      (try
        (if (nil? ticket)
          (response/found
            (cas-oppija-utils/parse-cas-oppija-login-url (or lang "fi") target))
        (let [rs (-> (http/do-get (cas-oppija-utils/parse-cas-oppija-ticket-validation-url ticket target))
                     (:body))
              parsed-attributes (cas-oppija-utils/parse-oppija-attributes-if-successful rs)]
          (if parsed-attributes
            (let [new-session-key (oss/generate-new-random-key)]
              (audit-log/log audit-logger
                             {:new       parsed-attributes
                              :operation audit-log/operation-oppija-login
                              :session   (:session request)
                              :id        {:oppija-session (oss/key-hash new-session-key)}})
              (oss/persist-session! new-session-key ticket parsed-attributes (user-agent request))
              (-> (response/found target)
                  (update :cookies (fn [c] (assoc c :oppija-session (oppija-session-cookie new-session-key))))))
            ;fixme, mitä tehdään jos tiketin validointi epäonnistui?
            (response/bad-request))))
      (catch Exception e
        (log/error e "Virhe oppijan tunnistautumisessa.")
        (response/internal-server-error))))
  (api/POST "/oppija" [:as request]
    (let [logout-request (get-in request [:params :logoutRequest])]
      (log/info "Received request for logout:" logout-request)
      (if-let [ticket (cas-oppija-utils/parse-ticket-from-lockout-request logout-request)]
        (let [res (oss/delete-session-by-ticket! ticket)]
          (log/info ticket ": db result" res)
          (if (= res 1)
            (response/ok)
            (response/not-found)))
        (log/warn "Something went wong when processing logout request..."))))
  (api/GET "/oppija/logout" [:as request]
    :query-params [{lang :- s/Str nil}]
    (try
      (let [oppija-session-key (get-in request [:cookies "oppija-session" :value])
            result (oss/delete-session-by-key! oppija-session-key)
            destination (cas-oppija-utils/parse-cas-oppija-logout-url (or (keyword lang) :fi))]
        (log/info "LOGOUT for oppija session; result" result ", dest" destination)
        (audit-log/log audit-logger
                       {:new       {}
                        :operation audit-log/operation-oppija-logout
                        :session   (:session request)
                        :id        {:oppija-session (some-> oppija-session-key oss/key-hash)}})
        (response/found destination))
      (catch Exception e
        (log/error e "Virhe oppijan uloskirjautumisessa.")
        (response/internal-server-error))))
  (api/GET "/session" [:as request]
    (try
      (let [session (read-oppija-session request)
            trimmed-session {:fields       (get-in session [:data :fields])
                             :display-name (get-in session [:data :display-name])
                             :auth-type    (get-in session [:data :auth-type])
                             :finnish-citizen (get-in session [:data :finnish-citizen])
                             :logged-in    (boolean (:logged-in session))
                             :eidas-id     (get-in session [:data :eidas-id])
                             :person-oid   (get-in session [:data :person-oid])
                             :seconds-left (or (:seconds_left session) 0)}]
        (response/ok trimmed-session))
      (catch Exception e
        (log/error e "Virhe haettaessa oppijan sessiota.")
        (response/internal-server-error))))))

(defn- virkailija-session-unauthorized []
  (response/unauthorized {:code :virkailija-session-not-found}))

(defn- edit-purposes
  "Siirron käyttötarkoitukset, joilla hakemusta saa käsitellä: uudelleenkirjoitus vain siihen siirretyllä
   istunnolla."
  [rewrite?]
  (if rewrite? ["rewrite"] ["modify"]))

(defn- submit-application-with-virkailija-session
  "Testihakemuksen lähetys virkailijan istunnolla."
  [{:keys [form-by-id-cache koodisto-cache tarjonta-service job-runner organization-service ohjausparametrit-service
           hakukohderyhma-settings-cache liiteri-cas-client maksut-service koski-service attachment-deadline-service]}
   audit-logger request application virkailija-session]
  (match (hakija-application-service/handle-application-submit
           form-by-id-cache
           koodisto-cache
           tarjonta-service
           job-runner
           organization-service
           ohjausparametrit-service
           hakukohderyhma-settings-cache
           audit-logger
           (-> application
               (dissoc :key :secret :virkailija-secret)
               (assoc :virkailija-session-edit (virkailija-session-edit virkailija-session false)))
           (:session request)
           liiteri-cas-client
           maksut-service
           false
           nil
           koski-service
           attachment-deadline-service)
         {:passed? false :failures failures :code code}
         (response/bad-request {:failures failures :code code})

         {:passed? true :id application-id :payment payment}
         (response/ok {:id application-id :payment payment})

         {:passed? true :id application-id}
         (response/ok {:id application-id})))

(defn- virkailija-edit-authorized?
  [{:keys [organization-service tarjonta-service suoritus-service]} virkailija-session application-key rewrite?]
  (handoff/authorized? organization-service tarjonta-service suoritus-service virkailija-session
                       (if rewrite? "rewrite" "modify")
                       application-key))

(defn api-routes [{:keys [tarjonta-service
                          person-service
                          job-runner
                          maksut-service
                          organization-service
                          ohjausparametrit-service
                          application-service
                          koski-service
                          koodisto-cache
                          form-by-id-cache
                          form-by-haku-oid-str-cache
                          temp-file-store
                          amazon-sqs
                          audit-logger
                          liiteri-cas-client
                          hakukohderyhma-settings-cache
                          attachment-deadline-service]
                   :as deps}]
  (api/context "/api" []
    :tags ["application-api"]
    (api/GET ["/haku/:haku-oid" :haku-oid #"[0-9\.]+"] []
      :summary "Gets form for haku"
      :path-params [haku-oid :- s/Str]
      :query-params [role :- [form-role/FormRole]]
      (if-let [form-with-tarjonta (form-service/fetch-form-by-haku-oid-str-cached
                                    form-by-haku-oid-str-cache
                                    haku-oid
                                    role)]
        (response/content-type (response/ok form-with-tarjonta)
                               "application/json")
        (response/not-found {})))
    (api/GET ["/hakukohde/:hakukohde-oid", :hakukohde-oid #"[0-9\.]+"] []
      :summary "Gets form for hakukohde"
      :path-params [hakukohde-oid :- s/Str]
      :query-params [role :- [form-role/FormRole]]
      (if-let [form-with-tarjonta (form-service/fetch-form-by-hakukohde-oid-str-cached
                                    tarjonta-service
                                    form-by-haku-oid-str-cache
                                    hakukohde-oid
                                    role)]
        (response/content-type (response/ok form-with-tarjonta)
                               "application/json")
        (response/not-found {})))
    (api/GET "/form/:key" []
      :path-params [key :- s/Str]
      :query-params [role :- [form-role/FormRole]]
      :return ataru-schema/FormWithContent
      (if-let [form (form-service/fetch-form-by-key key role form-by-id-cache
                                                    koodisto-cache nil false {} attachment-deadline-service nil nil)]
        (response/ok form)
        (response/not-found {})))
    (api/POST "/feedback" []
      :summary "Add feedback sent by applicant"
      :body [feedback ataru-schema/ApplicationFeedback]
      (if-let [saved-application (hakija-application-service/save-application-feedback feedback)]
        (do
          (palaute-client/send-application-feedback amazon-sqs feedback)
          (response/ok {:id (:id saved-application)}))
        (response/bad-request {})))
    (api/POST "/application" [:as request]
      :summary "Submit application"
      :body [application ataru-schema/Application]
      (let [session {:session request}
            tunnistautunut? (and (hakeminen-tunnistautuneena-enabled?)
                                 (:tunnistautunut application))
            oppija-session-from-db (when tunnistautunut?
                                     (read-oppija-session request))]
        (log/info "Submit application, tunnistautunut" tunnistautunut?
                  ", session logged in" (:logged-in oppija-session-from-db)
                  ", auth-type" (get-in oppija-session-from-db [:data :auth-type]))
        (match (hakija-application-service/handle-application-submit
                 form-by-id-cache
                 koodisto-cache
                 tarjonta-service
                 job-runner
                 organization-service
                 ohjausparametrit-service
                 hakukohderyhma-settings-cache
                 audit-logger
                 application
                 session
                 liiteri-cas-client
                 maksut-service
                 tunnistautunut?
                 oppija-session-from-db
                 koski-service
                 attachment-deadline-service)
               {:passed? false :failures failures :code code}
               (response/bad-request {:failures failures :code code})

               {:passed? true :id application-id :payment payment}
               (response/ok {:id application-id :payment payment})

               {:passed? true :id application-id}
               (response/ok {:id application-id}))))
    (api/PUT "/application" {session :session}
      :summary "Edit application"
      :body [application ataru-schema/Application]
      (match (hakija-application-service/handle-application-edit
               form-by-id-cache
               koodisto-cache
               tarjonta-service
               job-runner
               organization-service
               ohjausparametrit-service
               hakukohderyhma-settings-cache
               audit-logger
               application
               session
               liiteri-cas-client
               maksut-service
               attachment-deadline-service
               nil)
             {:passed? false :failures failures :code code}
             (response/bad-request {:failures failures :code code})

             {:passed? true :id application-id}
             (response/ok {:id application-id})))
    (api/GET "/oppija/application/:application-key" [:as request]
      :summary "Get submitted application of the logged in oppija"
      :path-params [application-key :- s/Str]
      :return ataru-schema/ApplicationWithPersonFormPaymentAndTutkinnot
      (let [oppija-session (read-oppija-session request)]
        (cond (not (hakeminen-tunnistautuneena-enabled?))
              (response/not-found {:error "Not found"})

              (not (:logged-in oppija-session))
              (response/unauthorized {:code :oppija-session-not-found})

              :else
              (case (oppija-application-access person-service audit-logger oppija-session application-key)
                :denied
                (response/not-found {:error "No application found"})

                :unavailable
                (response/service-unavailable {:error "Service unavailable"})

                :allowed
                (get-application form-by-id-cache
                                 koodisto-cache
                                 ohjausparametrit-service
                                 application-service
                                 organization-service
                                 tarjonta-service
                                 hakukohderyhma-settings-cache
                                 audit-logger
                                 (:session request)
                                 {:oppija               application-key
                                  :session-seconds-left (:seconds_left oppija-session)}
                                 liiteri-cas-client
                                 koski-service
                                 attachment-deadline-service
                                 (get-in oppija-session [:data :person-oid]))))))
    (api/PUT "/oppija/application" [:as request]
      :summary "Edit application of the logged in oppija"
      :body [application ataru-schema/Application]
      (let [oppija-session  (read-oppija-session request)
            application-key (:key application)]
        (cond (not (hakeminen-tunnistautuneena-enabled?))
              (response/not-found {:error "Not found"})

              (not (:logged-in oppija-session))
              (response/unauthorized {:code :oppija-edit-session-not-found})

              :else
              (case (oppija-application-access person-service audit-logger oppija-session application-key)
                :denied
                (response/not-found {:error "No application found"})

                :unavailable
                (response/service-unavailable {:code :internal-server-error})

                :allowed
                (match (hakija-application-service/handle-application-edit
                         form-by-id-cache
                         koodisto-cache
                         tarjonta-service
                         job-runner
                         organization-service
                         ohjausparametrit-service
                         hakukohderyhma-settings-cache
                         audit-logger
                         (-> application
                             (dissoc :secret :virkailija-secret)
                             (assoc :oppija-edit-key application-key))
                         (:session request)
                         liiteri-cas-client
                         maksut-service
                         attachment-deadline-service
                         oppija-session)
                       {:passed? false :failures failures :code code}
                       (response/bad-request {:failures failures :code code})

                       {:passed? true :id application-id}
                       (response/ok {:id application-id}))))))
    (api/GET "/virkailija/application/:application-key" [:as request]
      :summary "Get application for the virkailija session"
      :path-params [application-key :- s/Str]
      :query-params [{rewrite :- s/Bool false}]
      :return ataru-schema/ApplicationWithPersonFormPaymentAndTutkinnot
      (let [virkailija-session (read-virkailija-session request (edit-purposes rewrite) application-key)]
        (cond (nil? virkailija-session)
              (virkailija-session-unauthorized)

              (not (virkailija-edit-authorized? deps virkailija-session application-key rewrite))
              (response/forbidden {:code :virkailija-session-not-authorized})

              :else
              (get-application form-by-id-cache
                               koodisto-cache
                               ohjausparametrit-service
                               application-service
                               organization-service
                               tarjonta-service
                               hakukohderyhma-settings-cache
                               audit-logger
                               (:session request)
                               {:virkailija-session {:key      application-key
                                                     :oid      (get-in virkailija-session [:identity :oid])
                                                     :rewrite? rewrite}}
                               liiteri-cas-client
                               koski-service
                               attachment-deadline-service))))
    (api/PUT "/virkailija/application/:application-key" [:as request]
      :summary "Edit application with the virkailija session"
      :path-params [application-key :- s/Str]
      :query-params [{rewrite :- s/Bool false}]
      :body [application ataru-schema/Application]
      (let [virkailija-session (read-virkailija-session request (edit-purposes rewrite) application-key)]
        (cond (nil? virkailija-session)
              (virkailija-session-unauthorized)

              (not (virkailija-edit-authorized? deps virkailija-session application-key rewrite))
              (response/forbidden {:code :virkailija-session-not-authorized})

              (nil? (application-store/get-latest-application-by-key application-key))
              (response/not-found {:code :application-not-found})

              :else
              (match (hakija-application-service/handle-application-edit
                       form-by-id-cache
                       koodisto-cache
                       tarjonta-service
                       job-runner
                       organization-service
                       ohjausparametrit-service
                       hakukohderyhma-settings-cache
                       audit-logger
                       (-> application
                           (dissoc :secret :virkailija-secret)
                           (assoc :key application-key
                                  :virkailija-session-edit (virkailija-session-edit virkailija-session rewrite)))
                       (:session request)
                       liiteri-cas-client
                       maksut-service
                       attachment-deadline-service
                       nil)
                     {:passed? false :failures failures :code code}
                     (response/bad-request {:failures failures :code code})

                     {:passed? true :id application-id}
                     (response/ok {:id application-id})))))
    (api/POST "/virkailija/haku/:haku-oid/application" [:as request]
      :summary "Submit a test application to a haku with the virkailija session"
      :path-params [haku-oid :- s/Str]
      :body [application ataru-schema/Application]
      (let [virkailija-session (read-virkailija-session request ["create-haku"] haku-oid)]
        (cond (nil? virkailija-session)
              (virkailija-session-unauthorized)

              (not= haku-oid (:haku application))
              (response/forbidden {:code :virkailija-session-not-authorized})

              :else
              (submit-application-with-virkailija-session deps audit-logger request application virkailija-session))))
    (api/POST "/virkailija/form/:form-key/application" [:as request]
      :summary "Submit a test application to a form with the virkailija session"
      :path-params [form-key :- s/Str]
      :body [application ataru-schema/Application]
      (let [virkailija-session (read-virkailija-session request ["create-form"] form-key)]
        (cond (nil? virkailija-session)
              (virkailija-session-unauthorized)

              (or (some? (:haku application))
                  (not= form-key (:key (form-store/fetch-by-id (:form application)))))
              (response/forbidden {:code :virkailija-session-not-authorized})

              :else
              (submit-application-with-virkailija-session deps audit-logger request application virkailija-session))))
    (api/GET "/application" {session :session}
      :summary "Get submitted application by secret"
      :query-params [{secret :- s/Str nil}
                     {virkailija-secret :- s/Str nil}]
      :return ataru-schema/ApplicationWithPersonFormPaymentAndTutkinnot
      (cond (not-blank? secret)
            (get-application form-by-id-cache
                             koodisto-cache
                             ohjausparametrit-service
                             application-service
                             organization-service
                             tarjonta-service
                             hakukohderyhma-settings-cache
                             audit-logger
                             session
                             {:hakija secret}
                             liiteri-cas-client
                             koski-service
                             attachment-deadline-service)

            (not-blank? virkailija-secret)
              (get-application form-by-id-cache
                             koodisto-cache
                             ohjausparametrit-service
                             application-service
                             organization-service
                             tarjonta-service
                             hakukohderyhma-settings-cache
                             audit-logger
                             session
                             {:virkailija virkailija-secret}
                             liiteri-cas-client
                             koski-service
                             attachment-deadline-service)

            :else
            (response/bad-request {:code  :secret-expired
                                   :error "No secret given"})))
    (api/POST "/send-application-secret" []
      :summary "Sends application link with fresh secret to applicant"
      :body [request {:old-secret s/Str}]
      (do
        (hakija-application-service/create-new-secret-and-send-link
          attachment-deadline-service koodisto-cache tarjonta-service organization-service ohjausparametrit-service
          job-runner
          (:old-secret request))
        (response/ok {})))
    (api/GET "/omat-tutkinnot" [:as request]
      :summary "Returns exams from Koski for strongly authenticated applicant"
      :query-params [tutkinto-levels :- s/Str]
      :return [koski-schema/AtaruKoskiTutkinto]
      (let [session (read-oppija-session request)
            tutkinto-level-list (str/split tutkinto-levels #",")]
         (if-let [henkilo-oid (get-in session [:data :person-oid])]
          (if-let [oppija-response (koski/get-tutkinnot-for-oppija koski-service true henkilo-oid)]
            (response/ok (parse-koski-tutkinnot tutkinto-level-list (:opiskeluoikeudet oppija-response)))
            (response/ok []))
          (response/unauthorized {}))))
    (api/context "/files" []
      (api/GET "/signed-upload" []
        :summary "Permission to upload"
        :query-params [file-size :- s/Int
                       file-name :- s/Str]
        :middleware [normalizer/wrap-query-params-filename-normalizer]
        (response/ok
          (let [key (str (UUID/randomUUID))]
            {:key        key
             :signed-url (signed-upload/signed-url-for-direct-upload temp-file-store file-name file-size key)})))
      (api/PUT "/mark-upload-delivered" []
        :summary "Permission to upload"
        :query-params [file-id :- s/Str
                       file-name :- s/Str]
        :middleware [normalizer/wrap-query-params-filename-normalizer]
        (let [[status stored-file] (resumable-file/mark-upload-delivered-to-liiteri liiteri-cas-client file-id file-name)]
          (log/info "Upload delivered" file-name "bytes:" status)
          (case status
            :complete (response/created "" {:stored-file stored-file})
            :bad-request (response/bad-request {})
            :liiteri-error (response/internal-server-error {}))))
      (api/GET "/:key/signed-download" [:as request]
        :summary "Short-lived signed URL for downloading an attachment of the logged in oppija's application"
        :path-params [key :- s/Str]
        :query-params [application-key :- s/Str]
        :return {:url s/Str}
        (let [oppija-session (read-oppija-session request)]
          (cond (not (hakeminen-tunnistautuneena-enabled?))
                (response/not-found {:error "Not found"})

                (not (:logged-in oppija-session))
                (response/unauthorized {:code :oppija-session-not-found})

                :else
                (case (oppija-application-access person-service audit-logger oppija-session application-key)
                  :denied
                  (response/not-found {:error "No attachment found"})

                  :unavailable
                  (response/service-unavailable {:error "Service unavailable"})

                  :allowed
                  (if-let [metadata (try
                                      (hakija-application-service/downloadable-attachment-metadata
                                        liiteri-cas-client application-key key)
                                      (catch Exception e
                                        (log/error e "Could not get attachment metadata from Liiteri" key)
                                        ::unavailable))]
                    (if (= ::unavailable metadata)
                      (response/service-unavailable {:error "Service unavailable"})
                      (do (audit-log/log audit-logger
                                         {:new       {:attachmentKey key}
                                          :operation audit-log/operation-read
                                          :session   (:session request)
                                          :id        {:applicationOid application-key}
                                          :oid       (get-in oppija-session [:data :person-oid])})
                          (response/ok {:url (temp-file-store/signed-download-url temp-file-store
                                                                                  key
                                                                                  (:content-type metadata)
                                                                                  (:content-disposition metadata))})))
                    (response/not-found {:error "No attachment found"}))))))
      (api/DELETE "/:key" []
        :summary "Delete a file"
        :path-params [key :- s/Str]
        :return {:key s/Str}
        (if-let [resp (file-store/delete-file liiteri-cas-client key)]
          (response/ok resp)
          (response/bad-request {:failures (str "Failed to delete file with key " key)}))))
    (api/POST "/client-error" []
      :summary "Log client-side errors to server log"
      :body [error-details client-error/ClientError]
      (handle-client-error error-details))
    (api/GET "/postal-codes/:postal-code" [postal-code]
      :summary "Get name of postal office by postal code"
      (let [code (koodisto/get-postal-office-by-postal-code koodisto-cache postal-code)]
        (if-let [labels (:label code)]
          (response/ok labels)
          (response/not-found {}))))
    (api/GET "/koulutustyypit" []
      :summary "Get cached koulutustyypit from koodisto"
      (let [codes (koodisto/get-koulutustyypit koodisto-cache)]
        (response/ok codes)))
    (api/POST "/has-applied" [:as request]
      :summary "Check if a person has already applied"
      :body [has-applied-params ataru-schema/HasAppliedParams]
      (let [{:keys [haku-oid ssn email eidas-id]} has-applied-params
            oppija-session-from-db (read-oppija-session request)]
        (log/info "Checking has-applied for haku" haku-oid "by" (cond (some? ssn) "ssn" (some? eidas-id) "eidas-id" :else "email") "logged-in" (boolean (:logged-in oppija-session-from-db)))
        (cond (some? ssn)
              (response/ok (application-store/has-ssn-applied haku-oid ssn))
              (some? eidas-id)
              (response/ok (application-store/has-eidas-applied haku-oid eidas-id))
              (some? email)
              (response/ok (application-store/has-email-applied haku-oid email))
              :else
              (response/bad-request {:error "Either ssn, email or eidas-id is required"}))))
    (api/PUT "/selection-limit" []
      :summary "Selection limits"
      :query-params [{form-key :- s/Str nil}
                     {selection-id :- s/Str nil}
                     {selection-group-id :- s/Str nil}
                     {question-id :- s/Str nil}
                     {answer-id :- s/Str nil}]
      :return ataru-schema/FormSelectionLimit
      (try
        (response/ok
          (cond (and form-key selection-id question-id answer-id selection-group-id)
                (selection-limit/swap-selection form-key selection-id question-id answer-id selection-group-id)

                (and form-key question-id answer-id selection-group-id)
                (selection-limit/new-selection form-key question-id answer-id selection-group-id)

                (and form-key selection-id question-id selection-group-id)
                (selection-limit/remove-initial-selection form-key selection-id question-id selection-group-id)

                form-key
                (selection-limit/query-available-selections form-key)))
        (catch clojure.lang.ExceptionInfo _
          (response/conflict
            (selection-limit/query-available-selections form-key)))))))

(defn- render-application [lang]
  (let [public-config (json/generate-string (or (:public-config config) {}))]
    (selmer/render-file "templates/hakija.html" {:cache-fingerprint cache-fingerprint
                                                 :lang              (or lang "fi")
                                                 :config            public-config
                                                 :js-bundle-name    (or (-> config :server :js-bundle-names :hakija)
                                                                        "hakija-app.js")})))

(defn- wrap-referrer-policy
  [handler policy]
  (fn [request]
    (response/header (handler request) "Referrer-Policy" policy)))

(defrecord Handler []
  component/Lifecycle

  (start [this]
    (assoc this :routes (-> (api/api
                              {:swagger    {:spec "/hakemus/swagger.json"
                                            :ui   "/hakemus/api-docs"
                                            :data {:info {:version     "1.0.0"
                                                          :title       "Ataru Hakija API"
                                                          :description "Specifies the Hakija API for Ataru"}}
                                            :tags [{:name "application-api" :description "Application handling"}
                                                   {:name "secure-application-api" :description "Secure application handling"}]}
                               :exceptions {:handlers {::ex/request-parsing
                                                       (ex/with-logging ex/request-parsing-handler :warn)
                                                       ::ex/request-validation
                                                       (ex/with-logging ex/request-validation-handler :warn)
                                                       ::ex/response-validation
                                                       (ex/with-logging ex/response-validation-handler :error)
                                                       ::ex/default
                                                       (ex/with-logging ex/safe-handler :error)}}}
                              (when (is-dev-env?) james-routes)
                              (api/routes
                                (cook/wrap-cookies
                                  (api/context "/hakemus" []
                                    (api/middleware [session-client/wrap-session-client-headers]
                                                    test-routes
                                      (hakija-auth-routes this)
                                      (api-routes this)
                                      (api/GET ["/haku/:haku-oid/demo" :haku-oid #"[0-9\.]+"] []
                                        :path-params [haku-oid :- s/Str]
                                        :query-params [lang :- s/Str]
                                        (if (form-service/is-demo-allowed (:form-by-haku-oid-str-cache this) haku-oid)
                                          (response/temporary-redirect
                                            (str (-> config :public-config :applicant :service_url)
                                                 "/hakemus/haku/" haku-oid
                                                 "?demo=true"
                                                 "&lang=" lang))
                                          (response/not-found {})))
                                      (route/resources "/")
                                      (api/undocumented
                                        ; Virkailijan sessiopohjaiset sivut; oikeus tarkistetaan rajapinnoissa.
                                        (api/GET "/virkailija/application/:key" []
                                          :query-params [{lang :- s/Str nil}]
                                          (render-application lang))
                                        (api/GET "/virkailija/haku/:oid" []
                                          :query-params [{lang :- s/Str nil}]
                                          (render-application lang))
                                        (api/GET "/virkailija/form/:key" []
                                          :query-params [{lang :- s/Str nil}]
                                          (render-application lang))
                                        (api/GET "/haku/:oid" []
                                          :query-params [{lang :- s/Str nil}]
                                          (render-application lang))
                                        (api/GET "/hakukohde/:oid" []
                                          :query-params [{lang :- s/Str nil}]
                                          (render-application lang))
                                        (api/GET "/:key" []
                                          :query-params [{lang :- s/Str nil}]
                                          (render-application lang))
                                        (api/GET "/" []
                                          :query-params [{lang :- s/Str nil}]
                                          (render-application lang))))
                                    (route/not-found "<h1>Page not found</h1>")))))
                            (access-logging/wrap-access-logging)
                            (timbre-access-logging/wrap-timbre-access-logging
                              {:path (str (-> config :log :hakija-base-path)
                                          "/access_ataru-hakija"
                                          (when (:hostname env) (str "_" (:hostname env))))})
                            (wrap-gzip)
                            (wrap-referrer-policy "same-origin")
                            (cache-control/wrap-cache-control))))

  (stop [this]
    this))

(defn new-handler []
  (->Handler))
