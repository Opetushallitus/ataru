(ns ataru.virkailija.virkailija-routes
  (:require [ataru.applications.automatic-eligibility :as automatic-eligibility]
            [ataru.tutkintojen-tunnustaminen.tutkintojen-tunnustaminen-store :as tutkintojen-tunnustaminen-store]
            [ataru.applications.automatic-payment-obligation :as automatic-payment-obligation]
            [ataru.application.review-states :as review-states]
            [ataru.hakija.hakija-application-service :as hakija-application-service]
            [ataru.applications.application-access-control :as access-controlled-application]
            [ataru.applications.application-service :as application-service]
            [ataru.siirtotiedosto-service :as siirtotiedosto-service]
            [ataru.applications.application-store :as application-store]
            [ataru.applications.field-deadline :as field-deadline]
            [ataru.kk-application-payment.kk-application-payment-permit-check :as permit-check]
            [ataru.attachment-deadline.attachment-deadline-protocol :as attachment-deadline]
            [ataru.applications.excel-export :as excel]
            [ataru.hakukohde.hakukohde-store :as hakukohde-store]
            [ataru.applications.permission-check :as permission-check]
            [ataru.email.application-email-jobs :as email]
            [ataru.cache.cache-service :as cache]
            [ataru.config.core :refer [config]]
            [ataru.config.url-helper :as url-helper]
            [ataru.feature-config :as fc]
            [ataru.virkailija.authentication.virkailija-session-handoff :as handoff]
            [ring.util.codec :as codec]
            [ataru.cypress :as cypress]
            [ataru.files.file-store :as file-store]
            [ataru.forms.form-access-control :as access-controlled-form]
            [ataru.forms.form-feedback-service :as form-feedback-service]
            [ataru.forms.form-store :as form-store]
            [ataru.forms.hakukohderyhmat :as hakukohderyhmat]
            [ataru.haku.haku-service :as haku-service]
            [ataru.information-request.information-request-service :as information-request]
            [ataru.koodisto.koodisto :as koodisto]
            [ataru.middleware.cache-control :as cache-control]
            [ataru.middleware.session-timeout :as session-timeout]
            [clj-ring-db-session.session.session-client :as session-client]
            [ataru.maksut.maksut-protocol :as maksut-protocol]
            [ataru.middleware.user-feedback :as user-feedback]
            [ataru.schema.form-schema :as ataru-schema]
            [ataru.schema.form-element-schema :as form-schema]
            [ataru.schema.maksut-schema :as maksut-schema]
            [ataru.schema.koski-tutkinnot-schema :as koski-schema]
            [ataru.schema.priorisoiva-hakukohderyhma-schema :as priorisoiva-hakukohderyhma-schema]
            [ataru.statistics.statistics-service :as statistics-service]
            [ataru.tarjonta-service.tarjonta-protocol :as tarjonta]
            [ataru.translations.texts :as texts]
            [ataru.util.client-error :as client-error]
            [ataru.virkailija.authentication.auth-routes :refer [auth-routes]]
            [ataru.virkailija.authentication.virkailija-edit :as virkailija-edit]
            [ataru.organization-service.session-organizations :refer [organization-list] :as session-orgs]
            [ataru.organization-service.organization-selection :as organization-selection]
            [ataru.organization-service.organization-client :as organization-client]
            [ataru.organization-service.organization-service :as organization-service]
            [ataru.util.http-util :as http]
            [ataru.valintalaskentakoostepalvelu.valintalaskentakoostepalvelu-protocol :as valintalaskentakoostepalvelu]
            [ataru.valintaperusteet.service :as valintaperusteet]
            [ataru.valintaperusteet.client :as valintaperusteet-client]
            [ataru.valinta-laskenta-service.valintalaskentaservice-protocol :as vls]
            [ataru.valinta-tulos-service.valintatulosservice-protocol :as vts]
            [ataru.virkailija.authentication.auth-utils :as auth-utils]
            [ataru.ohjausparametrit.utils :as ohjausparametrit-utils]
            [clj-ring-db-session.authentication.auth-middleware :as crdsa-auth-middleware]
            [cheshire.core :as json]
            [cheshire.generate :refer [add-encoder]]
            [ataru.log.access-logging :as access-logging]
            [ataru.log.audit-log :as audit-log]
            [ataru.log.timbre-access-logging :as timbre-access-logging]
            [clojure.core.match :refer [match]]
            [clojure.java.io :as io]
            [clojure.string :as string]
            [clout.core :as clout]
            [com.stuartsierra.component :as component]
            [compojure.api.exception :as ex]
            [compojure.api.sweet :as api]
            [compojure.response :refer [Renderable]]
            [compojure.route :as route]
            [environ.core :refer [env]]
            [manifold.deferred]                             ;; DO NOT REMOVE! extend-protocol below breaks otherwise!
            [ataru.lokalisointi-service.lokalisointi-service :refer [get-virkailija-texts]]
            [ring.middleware.defaults :refer [wrap-defaults site-defaults]]
            [ring.middleware.gzip :refer [wrap-gzip]]
            [ring.middleware.session :as ring-session]
            [ring.util.io :as ring-io]
            [ring.swagger.json-schema :as json-schema]
            [ring.util.http-response :refer [ok internal-server-error not-found bad-request] :as response]
            [ring.util.response :refer [redirect header content-type] :as ring-util]
            [schema.core :as s]
            [selmer.parser :as selmer]
            [taoensso.timbre :as log]
            [ataru.user-rights :as user-rights]
            [ataru.util :as util]
            [ataru.hakija.hakija-form-service :as hakija-form-service]
            [ataru.temp-file-storage.temp-file-store :as temp-file-store]
            [ataru.suoritus.suoritus-service :as suoritus-service]
            [ataru.test-utils :refer [register-test-haku! unregister-test-haku!
                                      register-test-hakukohde! unregister-test-hakukohde!]]
            [ataru.time :as time]
            [ataru.applications.suoritus-filter :as suoritus-filter]
            [ataru.valintalaskentakoostepalvelu.pohjakoulutus-toinen-aste :as pohjakoulutus-toinen-aste]
            [ataru.virkailija.virkailija-application-service :as virkailija-application-service]
            [ataru.background-job.job :as job]
            [ataru.kk-application-payment.kk-application-payment-status-updater-job :as kk-application-payment-status-updater-job]
            [ataru.kk-application-payment.kk-application-payment-maksut-poller-job :as kk-application-payment-maksut-poller-job]
            [ataru.kk-application-payment.kk-application-payment :as kk-application-payment])
  (:import java.util.Locale
           java.time.ZoneId
           java.time.ZonedDateTime
           java.time.format.DateTimeFormatter
           java.time.temporal.ChronoField
           (java.text SimpleDateFormat)
           (java.util Date)
           (java.util UUID)))

;; Compojure will normally dereference deferreds and return the realized value.
;; This unfortunately blocks the thread. Since aleph can accept the un-realized
;; deferred, we extend compojure's Renderable protocol to pass the deferred
;; through unchanged so that the thread won't be blocked.
(extend-protocol Renderable
  manifold.deferred.Deferred
  (render [d _] d))

(def ^:private cache-fingerprint (System/currentTimeMillis))

(def client-page-patterns #"(editor|applications)")

(def client-routes
  (clout/route-compile "/:page" {:page client-page-patterns}))

(def client-sub-routes
  (clout/route-compile "/:page/*" {:page client-page-patterns}))

(add-encoder ZonedDateTime
             (fn [^ZonedDateTime d json-generator]
               (.writeString
                 json-generator
                 (.format (.with d ChronoField/MICRO_OF_SECOND 0) DateTimeFormatter/ISO_OFFSET_DATE_TIME))))

(def ^:private http-date-formatter
  (-> DateTimeFormatter/RFC_1123_DATE_TIME
      (.withLocale Locale/US)
      (.withZone (ZoneId/of "GMT"))))

(defn- parse-if-unmodified-since
  [s]
  (try
    (ZonedDateTime/parse s http-date-formatter)
    (catch Exception _
      (throw (new IllegalArgumentException
              (str "Ei voitu jäsentää otsaketta If-Unmodified-Since: " s))))))

(defn- format-last-modified
  [d]
  (-> d
      (time/to-time-zone (ZoneId/of "GMT"))
      (.withNano 0)
      (.plusSeconds 1)
      (.format http-date-formatter)))

(defmethod json-schema/convert-class ZonedDateTime [_ _] {:type "string"})

(defn render-virkailija-page
  [lang]
  (let [public-config (json/generate-string (or (:public-config config) {}))]
    (-> (selmer/render-file "templates/virkailija.html"
                            {:cache-fingerprint cache-fingerprint
                             :config            public-config
                             :front-properties  (url-helper/front-json)
                             :lang              (or lang "fi")
                             :js-bundle-name    (or (-> config :server :js-bundle-names :virkailija)
                                                    "virkailija-app.js")})
        (ok)
        (content-type "text/html"))))
(api/defroutes app-routes
  (api/undocumented
    (api/GET "/" {session :session} (render-virkailija-page (-> session :identity :lang)))
    (api/GET client-routes {session :session} (render-virkailija-page (-> session :identity :lang)))
    (api/GET client-sub-routes {session :session} (render-virkailija-page (-> session :identity :lang)))
    (api/GET "/virhe" {session :session} (render-virkailija-page (-> session :identity :lang)))))

(defn- create-wrap-database-backed-session [session-store]
  (fn [handler]
    (ring-session/wrap-session handler
                               {:root         "/lomake-editori"
                                :cookie-attrs {:secure (not (:dev? env))}
                                :store        session-store})))

(api/defroutes test-routes
  (api/undocumented
    ; Peilaa ataru.hakija.hakija-routes/test-routes:n vastaavat rekisteröinnit,
    ; koska hakija- ja virkailija-puoli ajetaan erillisinä prosesseina, joilla
    ; kummallakin on oma, prosessikohtainen mock-tarjonta-service-tila
    ; (defonce test-haut / test-hakukohteet). Testin pitää siis rekisteröidä
    ; testihakunsa/-hakukohteensa MOLEMPIIN prosesseihin, jotta virkailijan
    ; hakukohtainen hakemuslistaus (joka hakee haun tiedot tästä prosessista)
    ; löytää sen.
    (api/POST "/test/tarjonta/haku" []
      :body [haku {:oid s/Str
                   :ataruLomakeAvain s/Str
                   :hakukohdeOids [s/Str]
                   (s/optional-key :usePriority) s/Bool
                   (s/optional-key :kohdejoukkoUri) s/Str
                   (s/optional-key :kohdejoukonTarkenne) s/Str
                   (s/optional-key :hakutapaUri) s/Str
                   (s/optional-key :maksullinenKkHaku) s/Bool}]
      (if (:dev? env)
        (do (register-test-haku! haku)
            (ok {}))
        (route/not-found "Not found")))
    (api/DELETE "/test/tarjonta/haku/:oid" [oid]
      (if (:dev? env)
        (do (unregister-test-haku! oid)
            (ok {}))
        (route/not-found "Not found")))
    (api/POST "/test/tarjonta/hakukohde" []
      :body [hakukohde-muutos {:oid s/Str
                               (s/optional-key :hakuOid) s/Str
                               (s/optional-key :hakukohteenNimet) {s/Keyword s/Str}}]
      (if (:dev? env)
        (do (register-test-hakukohde! hakukohde-muutos)
            (ok {}))
        (route/not-found "Not found")))
    (api/DELETE "/test/tarjonta/hakukohde/:oid" [oid]
      (if (:dev? env)
        (do (unregister-test-hakukohde! oid)
            (ok {}))
        (route/not-found "Not found")))))

(defn- log-secret-minted
  "Auditlokimerkintä virkailijasalaisuuden luonnista (create/update/rewrite). Salaisuutta itseään
   ei kirjata: merkinnästä käy ilmi mihin ja millainen tunniste luotiin, ei tunnistetta."
  ([audit-logger session id secret-type]
   (log-secret-minted audit-logger session id secret-type nil))
  ([audit-logger session id secret-type extra]
   (audit-log/log audit-logger
                  {:new       (merge {:secret-type secret-type} extra)
                   :id        id
                   :session   session
                   :operation audit-log/operation-new})))

(defn- virkailija-session-edit-enabled? []
  (fc/feature-enabled? :virkailija-session-edit))

(defn- handoff-start-url
  "Hakemuspalvelun osoite, josta virkailijan istunnon siirto hakemuspalveluun alkaa."
  [purpose target lang]
  (str (-> config :public-config :applicant :service_url)
       "/hakemus/auth/virkailija/start?"
       (codec/form-encode (cond-> {:purpose purpose :target target}
                            (some? lang) (assoc :lang lang)))))

(defn- log-hakukohderyhma-config
  "Auditlokimerkintä hakukohderyhmän asetuksen muutoksesta. Kutsutaan vasta onnistuneen
   tallennuksen jälkeen: 409 tarkoittaa ettei mikään muuttunut.

   Poistossa arvo menee :old-kenttään kuten muissakin poistoissa, vaikka poistettua arvoa ei
   haetakaan erikseen kantaa vasten."
  [audit-logger session haku-oid hakukohderyhma-oid operation value]
  (audit-log/log audit-logger
                 (cond-> {:id        {:hakuOid            haku-oid
                                      :hakukohderyhmaOid  hakukohderyhma-oid}
                          :session   session
                          :operation operation}
                   (= operation audit-log/operation-delete) (assoc :old value)
                   (not= operation audit-log/operation-delete) (assoc :new value))))

(defn- log-link-resent
  "Auditlokimerkintä linkin uudelleenlähetyksestä. Lähetys kierrättää hakijan salaisuuden
   (application_store/add-new-secret-to-application), joten kyseessä on hakemuksen muutos eikä
   pelkkä luku — ilman tätä merkintää lokiin jää vain oikeustarkistuksen 'luku'-merkintä.
   Uutta salaisuutta ei kirjata."
  [audit-logger session application-key link-type]
  (audit-log/log audit-logger
                 {:new       {:link-type      link-type
                              :secret-rotated true}
                  :id        {:applicationOid application-key}
                  :session   session
                  :operation audit-log/operation-modify}))

(defn- superuser-only
  "Rekisterinpitäjille rajattu operaatio, josta syntyy auditlokimerkintä. Luvattomasta yrityksestä ei
   kirjata merkintää: 401 ei muuta mitään. Merkintä kirjataan ennen suoritusta, jotta se säilyy myös
   jos f heittää poikkeuksen.

   Operaatio tulee kutsujalta: välimuistin tyhjennys on poisto, taustatyön käynnistys lisäys."
  [session audit-logger id operation value f]
  (if (get-in session [:identity :superuser])
    (do (audit-log/log audit-logger
                       {:new       value
                        :id        id
                        :session   session
                        :operation operation})
        (f))
    (response/unauthorized {})))

(defn- job-types->audit-value
  "update-job-statuses ottaa rungon muodossa s/Any, joten merkintä kirjataan varovasti: audit-kutsu
   on ennen suoritusta eikä se saa kaatua väärän muotoiseen runkoon (siihen kaatuu vasta kysely)."
  [body]
  {:jobTypes (if (sequential? body)
               (mapv #(if (map? %)
                        (select-keys % [:job_type :enabled])
                        (str %))
                     body)
               (str body))})

(defn- handoff-failed
  "Virhesivu virkailijalle, kun istunnon siirto hakemuspalveluun ei onnistu. Syy kirjataan vain lokiin."
  [status reason]
  (log/warn "Virkailijan istunnon siirto hakemuspalveluun estettiin:" reason)
  (-> (response/ok "<h1>Hakemuksen avaaminen ei onnistunut. Sulje välilehti ja avaa hakemus uudelleen virkailijan näkymästä.</h1>")
      (response/status status)
      (response/content-type "text/html; charset=utf-8")))

(defn- handoff-routes
  "Virkailijan istunnon siirron toinen vaihe: hakemuspalvelu on asettanut selaimeen sidontaevästeen ja
   ohjannut tänne sen tiivisteen kanssa. Oikeus tarkistetaan uudelleen ennen tunnisteen luontia. Reitti on
   rajapintapolkujen ulkopuolella, jotta vanhentunut istunto ohjaa kirjautumaan eikä palauta JSON-virhettä,
   ja sallii vain saman sivuston pyynnöt, jotta toinen sivusto ei voi käynnistää siirtoa virkailijan nimissä."
  [{:keys [organization-service tarjonta-service suoritus-service audit-logger]}]
  ; clj-kondo ei tunne compojure-api-reitin sidontoja api/context- ja defroutes-muotojen ulkopuolella.
  #_{:clj-kondo/ignore [:unresolved-symbol]}
  (api/undocumented
    (api/GET "/virkailija-handoff" {session :session headers :headers}
      :query-params [purpose :- s/Str
                     target :- s/Str
                     binding-hash :- s/Str
                     {lang :- s/Str nil}]
      (cond
        (not (virkailija-session-edit-enabled?))
        (response/not-found)

        (= "cross-site" (get headers "sec-fetch-site"))
        (handoff-failed 403 "pyyntö tuli toiselta sivustolta")

        (not (and (contains? handoff/purposes purpose)
                  (not (string/blank? target))
                  (re-matches #"[0-9a-f]{64}" binding-hash)))
        (handoff-failed 400 "virheellinen käyttötarkoitus, kohde tai tiiviste")

        (not (handoff/authorized? organization-service tarjonta-service suoritus-service session purpose target))
        (handoff-failed 403 "ei oikeutta kohteeseen")

        :else
        (let [token (handoff/create-handoff-token! session purpose target binding-hash)]
          (log-secret-minted audit-logger session {:target target} (str "virkailija-handoff-" purpose))
          (response/temporary-redirect
            (str (-> config :public-config :applicant :service_url)
                 "/hakemus/auth/virkailija?"
                 (codec/form-encode (cond-> {:token token}
                                      (some? lang) (assoc :lang lang))))))))))

(defn api-routes [{:keys [organization-service
                          tarjonta-service
                          valintalaskentakoostepalvelu-service
                          valintaperusteet-service
                          liiteri-cas-client
                          job-runner
                          ohjausparametrit-service
                          localizations-cache
                          maksut-service
                          statistics-month-cache
                          statistics-week-cache
                          statistics-day-cache
                          temp-file-store
                          koodisto-cache
                          person-service
                          get-haut-cache
                          audit-logger
                          application-service
                          siirtotiedosto-service
                          suoritus-service
                          valinta-laskenta-service
                          valinta-tulos-service
                          form-by-id-cache
                          attachment-deadline-service]
                   :as   dependencies}]
  (api/context "/api" []
    :tags ["form-api"]

    (api/POST "/synthetic-applications" {session :session}
      :summary "Store one or more synthetic applications"
      :body [applications [ataru-schema/SyntheticApplication]]
      (if (get-in session [:identity :superuser])
        (let [submit-results (virkailija-application-service/batch-submit-synthetic-applications
                              applications
                                {:form-by-id-cache form-by-id-cache
                                 :koodisto-cache koodisto-cache
                                 :tarjonta-service tarjonta-service
                                 :organization-service organization-service
                                 :ohjausparametrit-service ohjausparametrit-service
                                 :person-service person-service
                                 :audit-logger audit-logger
                                 :job-runner job-runner
                                 :session session
                                 :attachment-deadline-service attachment-deadline-service})]
        (if (:success submit-results)
          (ok (:applications submit-results))
          (response/bad-request (:applications submit-results))))
         (response/unauthorized {})))

    (api/GET "/user-info" {session :session}
      (ok {:organizations         (organization-list session)
           :oid                   (-> session :identity :oid)
           :name                  (format "%s %s" (-> session :identity :first-name) (-> session :identity :last-name))
           :lang                  (-> session :identity :lang)
           :selected-organization (:selected-organization session)
           :superuser?            (-> session :identity :superuser)
           :suorituspalvelu-user? (-> session :identity :suorituspalvelu-user)}))

    (api/GET "/forms" {session :session}
      :summary "Return forms for editor view. Also used by external services.
                             In practice this is Tarjonta system only for now.
                             Return forms authorized with editor right (:form-edit).
                             If parameter hakukohderyhma-oid is supplied returns
                             only forms using that hakukohderyhma."
      :query-params [{hakukohderyhma-oid :- s/Str nil}
                     {include-closed :- s/Bool false}]
      :return {:forms [form-schema/Form]}
      (ok
        (access-controlled-form/get-forms-for-editor session tarjonta-service organization-service
                                                     hakukohderyhma-oid include-closed)))

    (api/GET "/forms/latest/:key" []
      :path-params [key :- s/Str]
      :return ataru-schema/FormWithContent
      :summary "Get content for latest version of form"
      (ok (->> (form-store/fetch-by-key key)
               (koodisto/populate-form-koodisto-fields koodisto-cache))))

    (api/GET "/forms/latest-by-haku/:haku-oid" []
      :path-params [haku-oid :- s/Str]
      :return ataru-schema/FormWithContent
      :summary "Get latest version of form using haku"
      (if-let [key (:ataru-form-key (tarjonta/get-haku tarjonta-service haku-oid))]
        (ok (->> (form-store/fetch-by-key key)
                 (koodisto/populate-form-koodisto-fields koodisto-cache)))
        (if-let [synthetic-key (ohjausparametrit-utils/synthetic-application-form-key ohjausparametrit-service haku-oid)]
          (do
            (log/info "Fetching synthetic application form with key" synthetic-key)
            (ok (->> (form-store/fetch-by-key synthetic-key)
                     (koodisto/populate-form-koodisto-fields koodisto-cache))))
          (response/not-found {:error (str "Form not found on haku " haku-oid)})))
        )

    (api/GET "/forms/:id" {session :session}
      :path-params [id :- Long]
      :return ataru-schema/FormWithContent
      :summary "Get content for form. Requires form edit rights to the form."
      (let [form (form-store/fetch-form id)]
        (cond
          (nil? form)
          (response/not-found {:error (str "Lomaketta " id " ei löydy")})

          (not (access-controlled-form/form-visible-to-user? form session tarjonta-service organization-service))
          (response/forbidden {:error (str "Käyttäjällä ei oikeutta lomakkeeseen " id)})

          :else
          (ok form))))

    (api/GET "/forms/:form-key/hakuaika-alkanut" {session :session}
      :path-params [form-key :- s/Str]
      :return {:hakuaika-alkanut s/Bool}
      :summary "Has hakuaika started in any haku or hakukohde using the form"
      (ok {:hakuaika-alkanut (boolean (access-controlled-form/hakuaika-alkanut-for-editor?
                                        form-key session tarjonta-service organization-service))}))

    (api/PUT "/forms/:id" {session :session}
      :summary "Edit form content"
      :path-params [id :- Long]
      :body [operations [ataru-schema/Operation]]
      (access-controlled-form/edit-form-with-operations id operations session tarjonta-service organization-service audit-logger)
      (ok {}))

    (api/PUT "/forms/:form-key/upsert-kk-application-payment-module" {session :session}
      :summary "Add or update kk-application-payment-module for given form"
      :path-params [form-key :- s/Str]
      (let [message (access-controlled-form/upsert-kk-application-payment-module form-key session audit-logger)]
        (ok message)))

    (api/PUT "/forms/:form-key/change-field-id" {session :session}
      :summary "Change id for form field."
      :path-params [form-key :- s/Str]
      :query-params [old-field-id :- s/Str
                    new-field-id :- s/Str]
      (access-controlled-form/update-field-id-in-form form-key old-field-id new-field-id session tarjonta-service organization-service audit-logger)
      (ok {}))

    (api/PUT "/forms/:form-key/update-payment-info" {session :session}
      :summary "Sets the payment type and amount(s) for the form."
      :path-params [form-key :- s/Str]
      :body [payment-info ataru-schema/FormPaymentInfo]
      (access-controlled-form/update-form-payment-info
        form-key
        (:paymentType payment-info)
        (:processingFee payment-info)
        (:decisionFee payment-info)
        session tarjonta-service organization-service audit-logger)
      (ok {}))

    (api/GET "/forms/:form-key/feedback/excel" {session :session}
      :summary "Download feedback given by applicants on the form as an Excel file. Requires form edit rights to the form."
      :path-params [form-key :- s/Str]
      :query-params [{lang :- (s/enum "fi" "sv" "en") "fi"}]
      (let [{:keys [filename body error]} (form-feedback-service/get-feedback-excel
                                            form-key
                                            (keyword lang)
                                            session
                                            tarjonta-service
                                            organization-service
                                            audit-logger)]
        (case error
          :not-found (response/not-found {:error (str "Lomaketta " form-key " ei löydy")})
          :forbidden (response/forbidden {:error (str "Käyttäjällä ei oikeutta lomakkeen " form-key " palautteisiin")})
          {:status  200
           :headers {"Content-Type"        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                     "Content-Disposition" (str "attachment; filename=" filename)}
           :body    body})))

    (api/PUT "/forms/:id/lock/:operation" {session :session}
      :path-params [id :- Long
                    operation :- (s/enum "open" "close")]
      :return {:locked (s/maybe ZonedDateTime)
               :id     Long}
      :summary "Toggle form locked state"
      (ok (access-controlled-form/update-form-lock id operation session tarjonta-service organization-service audit-logger)))

    (api/DELETE "/forms/:id" {session :session}
      :path-params [id :- Long]
      :summary "Mark form as deleted"
      (ok (access-controlled-form/delete-form id session tarjonta-service organization-service audit-logger)))

    (api/POST "/forms" {session :session}
      :summary "Persist changed form."
      :body [form ataru-schema/FormWithContent]
      (ok (access-controlled-form/post-form form session tarjonta-service organization-service audit-logger)))

    (api/POST "/client-error" []
      :summary "Log client-side errors to server log"
      :body [error-details client-error/ClientError]
      (do
        (client-error/log-client-error error-details)
        (ok {})))

    (api/POST "/email-template/:form-key/previews" []
      :path-params [form-key :- s/Str]
      :query-params [{form-allows-ht :- s/Bool false}]
      :body [body {:contents [ataru-schema/EmailTemplate]}]
      (ok (email/preview-submit-emails (:contents body) form-allows-ht)))

    (api/POST "/email-templates/:form-key" {session :session}
      :path-params [form-key :- s/Str]
      :query-params [{form-allows-ht :- s/Bool false}]
      :body [body {:contents [ataru-schema/EmailTemplate]}]
      ;; Sähköpostipohjat ovat lomakkeen konfiguraatiota, joten muokkaus vaatii saman
      ;; :form-edit-oikeuden kuin lomake itse.
      (ok (access-controlled-form/check-form-edit-authorized-by-key
            form-key
            session
            tarjonta-service
            organization-service
            (fn [] (email/store-email-templates form-key session (:contents body) form-allows-ht audit-logger)))))

    (api/GET "/email-templates/:form-key" []
      :path-params [form-key :- s/Str]
      :query-params [{form-allows-ht :- s/Bool false}]
      (ok (email/get-email-templates form-key form-allows-ht)))

    (api/context "/preview" []
      (api/GET "/haku/:haku-oid" {session :session}
        :path-params [haku-oid :- s/Str]
        :query-params [lang :- s/Str]
        (if-let [secret (if (virkailija-session-edit-enabled?)
                          ::handoff
                          (virkailija-edit/create-virkailija-create-secret session))]
          (if (= ::handoff secret)
            (response/temporary-redirect (handoff-start-url "create-haku" haku-oid lang))
            (do
              (log-secret-minted audit-logger session {:hakuOid haku-oid} "virkailija-create" {:lang lang})
              (response/temporary-redirect
                (str (-> config :public-config :applicant :service_url)
                     "/hakemus/haku/" haku-oid
                     "?virkailija-secret=" secret
                     "&lang=" lang))))
          (response/internal-server-error)))

      (api/GET "/form/:key" {session :session}
        :path-params [key :- s/Str]
        :query-params [lang :- s/Str]
        (if-let [secret (if (virkailija-session-edit-enabled?)
                          ::handoff
                          (virkailija-edit/create-virkailija-create-secret session))]
          (if (= ::handoff secret)
            (response/temporary-redirect (handoff-start-url "create-form" key lang))
            (do
              (log-secret-minted audit-logger session {:formKey key} "virkailija-create" {:lang lang})
              (response/temporary-redirect
                (str (-> config :public-config :applicant :service_url)
                     "/hakemus/" key
                     "?virkailija-secret=" secret
                     "&lang=" lang))))
          (response/internal-server-error))))

    (api/context "/background-jobs" []
      :tags ["background-jobs-api"]

      (api/POST "/start-kk-application-payment-maksut-poller-job" {session :session}
        :path-params []
        :summary "Triggers a job for updating maksut status for all open higher education application payments"
        (superuser-only
          session audit-logger {:job "kk-application-payment-maksut-poller"}
          audit-log/operation-new
          {:job "kk-application-payment-maksut-poller"}
          (fn []
            (kk-application-payment-maksut-poller-job/start-kk-application-payment-maksut-poller-job
              job-runner)
            (response/ok {}))))

      (api/POST "/start-kk-application-payment-status-updater-job-for-all" {session :session}
        :path-params []
        :summary "Triggers a job for updating internal payment status for all open higher education application payments"
        (superuser-only
          session audit-logger {:job "kk-payment-status-for-all"}
          audit-log/operation-new
          {:job "kk-payment-status-for-all"}
          (fn []
            (kk-application-payment-status-updater-job/start-update-kk-payment-status-for-all-job
              job-runner)
            (response/ok {}))))

      (api/POST "/start-kk-application-payment-status-updater-job/:person-oid/:term/:year" {session :session}
        :path-params [person-oid :- s/Str
                      term :- s/Str
                      year :- s/Int]
        :summary "Triggers a job for updating internal payment status for single higher education application payment"
        ;; year on s/Int, joten se on str:ttava: Target-kentät menevät setField(String, String):iin.
        (superuser-only
          session audit-logger {:personOid person-oid :term term :year (str year)}
          audit-log/operation-new
          {:job "kk-payment-status-for-person"}
          (fn []
            (kk-application-payment-status-updater-job/start-update-kk-payment-status-for-person-job
              job-runner
              person-oid
              term
              year)
            (response/ok {}))))

      (api/POST "/start-tutkintojen-tunnustaminen-submit-job/:application-id" {session :session}
        :path-params [application-id :- s/Int]
        (superuser-only
          session audit-logger {:applicationId (str application-id)} audit-log/operation-new
          {:job "tutkintojen-tunnustaminen-submit"}
          (fn []
            (tutkintojen-tunnustaminen-store/start-tutkintojen-tunnustaminen-submit-job
              job-runner
              application-id)
            (response/ok {}))))

      (api/POST "/start-tutkintojen-tunnustaminen-edit-job/:application-id" {session :session}
        :path-params [application-id :- s/Int]
        (superuser-only
          session audit-logger {:applicationId (str application-id)} audit-log/operation-new
          {:job "tutkintojen-tunnustaminen-edit"}
          (fn []
            (tutkintojen-tunnustaminen-store/start-tutkintojen-tunnustaminen-edit-job
              job-runner
              application-id)
            (response/ok {}))))

      (api/POST "/start-tutkintojen-tunnustaminen-information-request-jobs/:information-request-id" {session :session}
        :path-params [information-request-id :- s/Int]
        (superuser-only
          session audit-logger {:informationRequestId (str information-request-id)}
          audit-log/operation-new
          {:job "tutkintojen-tunnustaminen-information-request"}
          (fn []
            (if-let [information-request (information-request/get-information-request-by-id information-request-id)]
              (do (tutkintojen-tunnustaminen-store/start-tutkintojen-tunnustaminen-information-request-jobs
                    job-runner
                    information-request)
                  (response/ok {}))
              (response/not-found {:error (str "Information request not found with id " information-request-id)})))))

      (api/POST "/start-automatic-eligibility-if-ylioppilas-job/:application-id" {session :session}
        :path-params [application-id :- s/Int]
        (superuser-only
          session audit-logger {:applicationId (str application-id)} audit-log/operation-new
          {:job "automatic-eligibility-if-ylioppilas"}
          (fn []
            (automatic-eligibility/start-automatic-eligibility-if-ylioppilas-job
              job-runner
              application-id)
            (response/ok {}))))

      (api/POST "/start-automatic-eligibility-if-ylioppilas-job-for-haku/:haku-oid" {session :session}
        :path-params [haku-oid :- s/Str]
        (superuser-only
          session audit-logger {:hakuOid haku-oid} audit-log/operation-new
          {:job "automatic-eligibility-if-ylioppilas-for-haku"}
          (fn []
            (application-service/start-automatic-eligibility-if-ylioppilas-job-for-haku
              job-runner
              haku-oid)
            (response/ok {}))))

      (api/POST "/start-automatic-payment-obligation-job/:person-oid" {session :session}
        :path-params [person-oid :- s/Str]
        (superuser-only
          session audit-logger {:personOid person-oid} audit-log/operation-new
          {:job "automatic-payment-obligation"}
          (fn []
            (automatic-payment-obligation/start-automatic-payment-obligation-job
              job-runner
              person-oid)
            (response/ok {}))))

      (api/POST "/start-automatic-payment-obligation-job-for-haku/:haku-oid" {session :session}
        :path-params [haku-oid :- s/Str]
        (superuser-only
          session audit-logger {:hakuOid haku-oid} audit-log/operation-new
          {:job "automatic-payment-obligation-for-haku"}
          (fn []
            (automatic-payment-obligation/start-automatic-payment-obligation-job-for-haku
              job-runner
              haku-oid)
            (response/ok {}))))

      (api/POST "/start-submit-jobs/:application-id" {session :session}
        :path-params [application-id :- s/Int]
        (superuser-only
          session audit-logger {:applicationId (str application-id)} audit-log/operation-new
          {:job "submit-jobs"}
          (fn []
            (hakija-application-service/start-submit-jobs
              attachment-deadline-service
              koodisto-cache
              tarjonta-service
              organization-service
              ohjausparametrit-service
              job-runner
              application-id
              nil)
            (response/ok {}))))

      ;; Ei auditlokitusta: tämä on rekisterinpitäjille rajattu luku taustatöiden asetuksista,
      ;; ei henkilötietoa eikä muutos.
      (api/GET "/list-job-statuses" {session :session}
        (if (get-in session [:identity :superuser])
          (response/ok (job/get-job-types job-runner))
          (response/unauthorized {})))

      (api/POST "/update-job-statuses" {session :session}
        :body [body s/Any]
        ;; Tämä kytkee ajastettuja taustatöitä päälle ja pois (UPDATE job_types SET enabled).
        ;; Pois kytketty työ epäonnistuu hiljaa toistaiseksi, joten merkintä kertoo mitkä työt
        ;; ja mihin tilaan.
        (superuser-only
          session audit-logger {:job "job-types"} audit-log/operation-modify
          (job-types->audit-value body)
          (fn []
            (response/ok (job/update-job-types job-runner body))))))

    (api/context "/post-process" []
      :tags ["post-process-api"]
      (api/POST "/application-attachments/:application-key" {session :session}
        :summary "Post process application attachments"
        :path-params [application-key :- s/Str]
        (if (get-in session [:identity :superuser])
          (do
            (hakija-application-service/handle-application-attachment-post-process
              koodisto-cache
              tarjonta-service
              organization-service
              ohjausparametrit-service
              application-key
              audit-logger
              session)
            (response/ok {}))
          (response/unauthorized {}))))

    (api/context "/applications" []
      :tags ["applications-api"]

      (api/POST "/mass-update" {session :session}
        :body [body {:application-keys [s/Str]
                     :hakukohde-oid    (s/maybe s/Str)
                     :hakukohde-oids-for-hakukohderyhma (s/maybe [s/Str])
                     :from-state       (apply s/enum (map first review-states/application-hakukohde-processing-states))
                     :to-state         (apply s/enum (map first review-states/application-hakukohde-processing-states))}]
        :summary "Update list of application-hakukohde with given state to new state"
        (if-some [updated-count
                  (application-service/mass-update-application-states
                    application-service
                    session
                    (:application-keys body)
                    (if-let [hakukohde-oid (:hakukohde-oid body)]
                      [hakukohde-oid]
                      (:hakukohde-oids-for-hakukohderyhma body))
                    (:from-state body)
                    (:to-state body))]
          (response/ok {:updated-count updated-count})
          (response/unauthorized {:error (str "Hakemusten "
                                              (clojure.string/join ", " (:application-keys body))
                                              " käsittely ei ole sallittu")})))

      (api/POST "/list" {session :session}
        :body [body ataru-schema/RequestApplicationQuery]
        :summary "Return applications header-level info for form"
        :return ataru-schema/ApplicationQueryResponse
        (let [{:keys [query errors]} (application-service/coerce-and-validate-application-query body)]
          (if errors
            (response/bad-request {:errors errors})
            (if-let [result (application-service/query-applications-paged
                              application-service
                              session
                              query)]
              (response/ok result)
              (response/bad-request)))))

      (api/GET "/oppilaitos/:oppilaitos-oid/luokat" {session :session}
        :path-params [oppilaitos-oid :- String]
        :summary "Returns classes of given school"
        :return [String]
        (let [year (suoritus-filter/year-for-suoritus-filter (time/now))]
          (ok (suoritus-service/oppilaitoksen-luokat suoritus-service oppilaitos-oid year))))

      (api/GET "/:hakemus-oid/luokka" {session :session}
        :path-params [hakemus-oid :- String]
        :summary "Returns opiskelijan luokkatieto information from suorituspalvelu"
        :return ataru-schema/OpiskelijaLuokkatietoResponse
        (if (access-controlled-application/applications-access-authorized-including-opinto-ohjaaja?
              organization-service tarjonta-service suoritus-service session [hakemus-oid] [:view-applications :edit-applications])
          (let [luokka (virkailija-application-service/get-opiskelijan-luokkatieto hakemus-oid organization-service suoritus-service)]
            (if luokka
              (response/ok luokka)
              (response/not-found {:error (str "Opiskelijan luokkatieto information not found for hakemus-oid " hakemus-oid)})))
          (response/unauthorized)))

      (api/GET "/virkailija-settings" {session :session}
        :return ataru-schema/VirkailijaSettings
        (ok (virkailija-edit/get-review-settings session)))

      (api/GET "/virkailija-texts" {session :session}
        (ok (if (:dev? env)
              (merge texts/general-texts texts/state-translations texts/virkailija-texts)
              (get-virkailija-texts localizations-cache))))

      (api/POST "/review-setting" {session :session}
        :body [review-setting ataru-schema/ReviewSetting]
        :return ataru-schema/ReviewSetting
        (ok (virkailija-edit/set-review-setting review-setting session)))

      (api/GET "/:application-key" {session :session}
        :path-params [application-key :- String]
        :query-params [{newest-form :- s/Bool false}]
        :summary "Return application details needed for application review, including events and review data"
        :return {:application                  ataru-schema/ApplicationWithPerson
                 :events                       [ataru-schema/Event]
                 :review                       ataru-schema/Review
                 :review-notes                 [ataru-schema/ReviewNote]
                 :attachment-reviews           ataru-schema/AttachmentReviews
                 :hakukohde-reviews            ataru-schema/HakukohdeReviews
                 :form                         ataru-schema/FormWithContent
                 (s/optional-key :latest-form) form-schema/Form
                 :information-requests         [ataru-schema/InformationRequest]
                 (s/optional-key :master-oid)  (s/maybe s/Str)
                 (s/optional-key :kk-payment) (s/maybe ataru-schema/KkPaymentState)
                 (s/optional-key :kk-payment-permit-checks) [ataru-schema/KkPaymentPermitCheck]
                 (s/optional-key :koski-tutkinnot) (s/maybe [koski-schema/AtaruKoskiTutkinto])}
        (if-let [application (application-service/get-application-with-human-readable-koodis
                              application-service
                              application-key
                              session
                              newest-form)]
          (response/ok application)
          (response/unauthorized {:error (str "Hakemuksen "
                                              application-key
                                              " käsittely ei ole sallittu")})))

      (api/GET "/:application-key/modify" {session :session}
        :path-params [application-key :- String]
        :summary "Get HTTP redirect response for modifying a single application in Hakija side"
        (let [allowed? (access-controlled-application/application-edit-authorized?
                         organization-service
                         tarjonta-service
                         suoritus-service
                         session
                         application-key)]
          (cond
            (not allowed?)
            (response/bad-request)

            (virkailija-session-edit-enabled?)
            (response/temporary-redirect (handoff-start-url "modify" application-key nil))

            :else
              (let [virkailija-update-secret (virkailija-edit/create-virkailija-update-secret
                                             session
                                             application-key)
                  modify-url               (str (-> config :public-config :applicant :service_url)
                                                "/hakemus?virkailija-secret="
                                                virkailija-update-secret)]
              (log-secret-minted audit-logger session {:applicationOid application-key} "virkailija-update")
              (response/temporary-redirect modify-url)))))

      (api/GET "/:application-key/rewrite-modify" {session :session}
        :path-params [application-key :- String]
        :summary "Get HTTP redirect response for modifying a single application in Hakija side"
        (let [allowed? (and (access-controlled-application/applications-access-authorized? organization-service
                                                                                           tarjonta-service
                                                                                           session
                                                                                           [application-key]
                                                                                           [:edit-applications])
                            (-> session :identity :superuser))]
          (cond
            (not allowed?)
            (response/bad-request)

            (virkailija-session-edit-enabled?)
            (response/temporary-redirect (handoff-start-url "rewrite" application-key nil))

            :else
            (let [virkailija-rewrite-secret (virkailija-edit/create-virkailija-rewrite-secret
                                              session
                                              application-key)
                  modify-url                (str (-> config :public-config :applicant :service_url)
                                                 "/hakemus?virkailija-secret="
                                                 virkailija-rewrite-secret)]
              (log-secret-minted audit-logger session {:applicationOid application-key} "virkailija-rewrite")
              (response/temporary-redirect modify-url)))))

      (api/POST "/:application-key/resend-modify-link" {session :session}
        :path-params [application-key :- String]
        :summary "Send the modify application link to the applicant via email"
        :return ataru-schema/Event
        (if-let [resend-event (application-service/send-modify-application-link-email
                                application-service
                                attachment-deadline-service
                                application-key
                                nil
                                session)]
          (do
            (log-link-resent audit-logger session application-key "modify")
            (response/ok resend-event))
          (response/bad-request)))

      (api/GET "/:application-key/field-deadline" {session :session}
        :path-params [application-key :- s/Str]
        :return [ataru-schema/FieldDeadline]
        (let [response (attachment-deadline/get-field-deadlines-authorized
                         attachment-deadline-service
                         organization-service
                         tarjonta-service
                         audit-logger
                         session
                         application-key)]
          (case response
            :unauthorized (response/unauthorized {:error "Unauthorized"})
            nil (response/not-found {:error "Not found"})
            (cond-> (response/ok (map #(dissoc % :last-modified) response))
                    (not-empty response)
                    (response/header
                      "Last-Modified"
                      (->> response
                           (map :last-modified)
                           (apply max-key #(-> % time/to-instant .toEpochMilli))
                           format-last-modified))))))

      (api/GET "/:application-key/field-deadline/:field-id" {session :session}
        :path-params [application-key :- s/Str
                      field-id :- s/Str]
        :return ataru-schema/FieldDeadline
        (let [response (field-deadline/get-field-deadline
                         organization-service
                         tarjonta-service
                         audit-logger
                         session
                         application-key
                         field-id)]
          (case response
            :unauthorized (response/unauthorized {:error "Unauthorized"})
            nil (response/not-found {:error "Not found"})
            (-> (response/ok (dissoc response :last-modified))
                (response/header
                  "Last-Modified"
                  (format-last-modified (:last-modified response)))))))

      (api/PUT "/:application-key/field-deadline/:field-id" {session :session}
        :path-params [application-key :- s/Str
                      field-id :- s/Str]
        :body [body ataru-schema/RequestFieldDeadlineBody]
        :header-params [{if-unmodified-since :- s/Str nil}
                        {if-none-match :- s/Str nil}]
        :return ataru-schema/FieldDeadline
        (let [{normalized-body :body errors :errors}
              (application-service/coerce-and-validate-field-deadline-body body)]
          (if errors
            (response/bad-request {:errors errors})
            (let [if-unmodified-since (when (not= "*" if-none-match)
                                        (parse-if-unmodified-since if-unmodified-since))
                  response            (field-deadline/put-field-deadline
                                        organization-service
                                        tarjonta-service
                                        audit-logger
                                        session
                                        application-key
                                        field-id
                                        (:deadline normalized-body)
                                        if-unmodified-since)]
              (case response
                :unauthorized (response/unauthorized {:error "Unauthorized"})
                nil (response/conflict {:error (if (some? if-unmodified-since)
                                                 (str "Field deadline modified since " if-unmodified-since)
                                                 "Field deadline exists")})
                (-> (response/ok (dissoc response :last-modified))
                    (response/header
                      "Last-Modified"
                      (format-last-modified (:last-modified response)))))))))

      (api/DELETE "/:application-key/field-deadline/:field-id" {session :session}
        :path-params [application-key :- s/Str
                      field-id :- s/Str]
        :header-params [if-unmodified-since :- s/Str]
        :return ataru-schema/FieldDeadline
        (let [response (field-deadline/delete-field-deadline
                         organization-service
                         tarjonta-service
                         audit-logger
                         session
                         application-key
                         field-id
                         (parse-if-unmodified-since if-unmodified-since))]
          (case response
            :unauthorized (response/unauthorized {:error "Unauthorized"})
            nil (response/conflict {:error (str "Field deadline modified since " if-unmodified-since)})
            (response/no-content))))

      (api/PUT "/:application-key/kk-payment-permit-check/:attachment-key" {session :session}
        :path-params [application-key :- s/Str
                      attachment-key :- s/Str]
        :body [body ataru-schema/KkPaymentPermitCheckBody]
        :summary "Store virkailija's notes on a kk application payment residence permit attachment"
        :return {:check  ataru-schema/KkPaymentPermitCheck
                 :events [ataru-schema/Event]}
        (let [response (permit-check/save-permit-check
                         organization-service
                         tarjonta-service
                         audit-logger
                         session
                         application-key
                         attachment-key
                         body)]
          (case response
            :not-found (response/not-found {:error (str "Application " application-key " not found")})
            :unauthorized (response/unauthorized {:error "Unauthorized"})
            :bad-request (response/bad-request {:error (str "Attachment " attachment-key " is not a residence permit attachment")})
            :attachment-not-selected (response/bad-request {:error (str "Attachment " attachment-key " is not the residence permit attachment of the selected document option")})
            :invalid-permit-valid-until (response/bad-request {:error (str "Permit card validity date " (:permit-valid-until body) " is out of range")})
            (response/ok {:check  response
                          :events (application-service/get-application-events organization-service application-key)}))))

      (api/POST "/notes/:application-key" {session :session}
        :summary "Add new review note for the application"
        :return ataru-schema/ReviewNote
        :body [note {:notes                       s/Str
                     :application-key             s/Str
                     (s/optional-key :hakukohde)  s/Str
                     (s/optional-key :state-name) ataru-schema/HakukohdeReviewTypeNames}]
        (if-let [note (application-service/add-review-note
                        application-service
                        session
                        note)]
          (response/ok note)
          (response/unauthorized {:error (str "Hakemuksen "
                                              (:application-key note)
                                              " käsittely ei ole sallittu")})))
      (api/POST "/mass-notes" {session :session}
        :summary "Add new review notes for applications, mass operation"
        :return [ataru-schema/ReviewNote]
        :body [body {:notes                       s/Str
                     :application-keys            [s/Str]
                     (s/optional-key :hakukohde)  (s/maybe s/Str)
                     (s/optional-key :state-name) ataru-schema/HakukohdeReviewTypeNames}]
        (if-let [notes (application-service/add-review-notes
                        application-service
                        session
                        body)]
          (response/ok notes)
          (response/unauthorized {:error "Hakemuksien käsittely ei ole sallittu"})))

      (api/DELETE "/notes/:note-id" {session :session}
        :summary "Remove note"
        :return {:id s/Int}
        :path-params [note-id :- s/Int]
        (case (application-service/remove-review-note application-service session note-id)
          :not-found    (response/not-found {:error (str "Muistiinpanoa " note-id " ei löytynyt")})
          ;; 403 eikä 401: käyttöliittymä näyttää 403:n virheviestin, 401 tulkitaan istunnon päättymiseksi
          :unauthorized (response/forbidden {:error (str "Muistiinpanon " note-id " poisto ei ole sallittu")})
          ;; Muut tapaukset: poisto onnistui, tai nil eli muistiinpano oli jo poistettu
          ;; kirjoitushetkellä. Poisto on idempotentti, joten molemmissa lopputulos on
          ;; kutsujan haluama eikä virhettä ole syytä näyttää.
          (response/ok {:id note-id})))

      (api/PUT "/review" {session :session}
        :summary "Update existing application review"
        :body [review ataru-schema/Review]
        :return {:events [ataru-schema/Event]
                 :needs-refresh s/Bool}
        (let [result (application-service/save-application-review
                          application-service
                          session
                          review)]
          (case result
            :forbidden (response/forbidden {:error "Sinulla on valittuna hakukohde jonka käsittelyyn ei ole oikeuksia, käsittelytietoja ei tallennettu."})
            nil (response/unauthorized {:error (str "Hakemuksen "
                                                 (:application-key review)
                                                 " käsittely ei ole sallittu")})
            (response/ok result))))

      (api/POST "/information-request" {session :session}
        :body [information-request ataru-schema/NewInformationRequest]
        :summary "Send an information request to an applicant"
        :return ataru-schema/InformationRequest
        (if (access-controlled-application/applications-access-authorized?
              organization-service
              tarjonta-service
              session
              [(:application-key information-request)]
              [:edit-applications])
          (if (seq (application-store/nonexistent-application-keys [(:application-key information-request)]))
            (response/not-found {:error (str "Hakemusta "
                                             (:application-key information-request)
                                             " ei löydy")})
            (-> (information-request/store session
                                           (-> information-request
                                               (assoc :message-type
                                                      (if (information-request :single-message)
                                                        (-> "single-information-request")
                                                        (-> "information-request"))))
                                           job-runner)
                (dissoc :reminder-processed-time)
                (assoc :first-name (get-in session [:identity :first-name])
                       :last-name (get-in session [:identity :last-name]))
                response/ok))
          (response/unauthorized {:error (str "Hakemuksen "
                                              (:application-key information-request)
                                              " käsittely ei ole sallittu")})))

      (api/POST "/mass-information-request" {session :session}
        :body [body {:message-and-subject {:message ataru-schema/InformationRequestMessage
                                           :subject ataru-schema/InformationRequestSubject}
                     :add-update-link     s/Bool
                     :recipient-target    ataru-schema/InformationRequestRecipientTarget
                     :application-keys    [s/Str]}]
        :summary "Send information requests to multiple applicants"
        :return {}
        (if (access-controlled-application/applications-access-authorized-including-opinto-ohjaaja?
              organization-service
              tarjonta-service
              suoritus-service
              session
              (:application-keys body)
              [:edit-applications])
          (if-let [nonexistent-keys (seq (application-store/nonexistent-application-keys (:application-keys body)))]
            (response/bad-request {:error            "Kaikkia hakemuksia ei löydy, viestejä ei lähetetty"
                                   :application-keys nonexistent-keys})
            (do (information-request/mass-store
                 (assoc (:message-and-subject body)
                        :recipient-target (:recipient-target body)
                        :add-update-link (:add-update-link body)
                        :message-type "mass-information-request")
                  (:application-keys body)
                  (get-in session [:identity :oid])
                  job-runner)
                (response/accepted {})))
          (response/unauthorized {:error "Hakemusten käsittely ei ole sallittu"})))

      (api/POST "/excel" {session :session}
        :body-params [application-keys :- [s/Str]
                      filename :- s/Str
                      {selected-hakukohde :- s/Str nil}
                      {selected-hakukohderyhma :- s/Str nil}
                      {export-mode :- (s/enum "ids-only" "with-defaults") "ids-only"}
                      {included-ids :- [s/Str] []}
                      {sort-by-field :- s/Str "created-time"}
                      {sort-order :- (s/enum "asc" "desc") "desc"}
                      {CSRF :- s/Str nil}]
        :summary "Generate Excel sheet for applications given by ids (and which the user has rights to view)"
        (let [size-limit       40000]
          (log/info "Yritetään" (count application-keys) "hakemuksen excelin luontia")
          (if (< size-limit (count application-keys))
            (response/request-entity-too-large
              {:error (str "Cannot create excel for more than " size-limit " applications")})
            (let [included-ids (set included-ids)
                  ids-only? (= export-mode "ids-only")
                  xls          (application-service/get-excel-report-of-applications-by-key
                                application-service
                                application-keys
                                selected-hakukohde
                                selected-hakukohderyhma
                                included-ids
                                ids-only?
                                sort-by-field
                                sort-order
                                session)]
              (if xls
                {:status  200
                 :headers {"Content-Type"        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                           "Content-Disposition" (str "attachment; filename=" (excel/create-filename filename))}
                 :body    xls}
                (response/unauthorized))))))

      (api/GET "/:application-key/changes" {session :session}
        :summary "Get changes made to an application in version x"
        :path-params [application-key :- s/Str]
        :return [s/Any]
        (if-let [result (application-service/get-application-version-changes
                          application-service
                          koodisto-cache
                          session
                          application-key)]
          (response/ok result)
          (response/unauthorized {:error (str "Hakemuksen "
                                              application-key
                                              " käsittely ei ole sallittu")})))

      (api/POST "/mass-delete" {session :session}
        :query-params [ataru-delete-secret :- s/Str
                       delete-ordered-by :- s/Str
                       reason-of-delete :- s/Str]
        :body [body {:application-keys [s/Str]}]
        :summary "Delete all application data by list of application keys"
        (if (= ataru-delete-secret (get-in config [:application-delete-key :secret-key]))
          (if-let [result (application-service/mass-delete-application-data
                          application-service
                          session
                          (:application-keys body)
                          delete-ordered-by
                          reason-of-delete)]
          (response/ok {:not-deleted-keys result})
          (response/unauthorized {:error (str "Hakemusten "
                                              (clojure.string/join ", " (:application-keys body))
                                              " poisto ei ole sallittu")}))
          (response/unauthorized {:error (str "Delete-secret ei vastaa haluttua. Hakemusten "
                                              (clojure.string/join ", " (:application-keys body))
                                              " poisto ei ole sallittu")})))

    (api/POST "/mass-inactivate" {session :session}
      :body [body {:application-keys [s/Str]
                   :message s/Str}]
      :summary "Inactivate applications by list of application keys. Returns list of application keys that were not inactivated."
      (if-let [result (application-service/mass-inactivate-applications
                       application-service
                       session
                       (:application-keys body)
                       (:message body))]
        (response/ok {:not-inactivated-keys result})
        (response/unauthorized {:error (str "Hakemusten "
                                            (clojure.string/join ", " (:application-keys body))
                                            " passivointi ei ole sallittu")})))

    (api/POST "/mass-reactivate" {session :session}
       :body [body {:application-keys [s/Str]
                    :message s/Str}]
       :summary "Reactivate inactive applications by list of application keys. Returns list of application keys that were not reactivated."
       (if-let [result (application-service/mass-reactivate-applications
                        application-service
                        session
                        (:application-keys body)
                        (:message body))]
         (response/ok {:not-reactivated-keys result})
         (response/unauthorized {:error (str "Hakemusten "
                                             (clojure.string/join ", " (:application-keys body))
                                             " aktivointi ei ole sallittu")}))))


    ;; Välimuistien tyhjennys hidastaa sekä virkailija- että hakijapuolta (samat välimuistit palvelevat molempia),
    ;; joten se on rajattu rekisterinpitäjille.
    (api/context "/cache" []
      (api/POST "/clear" {session :session}
        :summary "Clear all caches"
        (superuser-only
          session audit-logger {:cache "all"} audit-log/operation-delete
          {:attempted-operation "clear-all-caches"}
          (fn []
            (doseq [[key dep] dependencies
                    :when (clojure.string/ends-with? (name key) "-cache")]
              (cache/clear-all dep))
            (response/ok {}))))
      (api/POST "/clear/:cache" {session :session}
        :path-params [cache :- s/Str]
        :summary "Clear an entire cache map of its entries"
        (superuser-only
          session audit-logger {:cache cache} audit-log/operation-delete
          {:attempted-operation "clear-cache"}
          (fn []
            ;; Tuntematon nimi antoi ennen nil:n protokollakutsuun eli 500:n. Oikeustarkistus
            ;; on tätä ennen, jotta olemassa olevia välimuistinimiä ei voi kartoittaa 404:llä.
            (if-let [dep (get dependencies (keyword (str cache "-cache")))]
              (do (cache/clear-all dep)
                  (response/ok {}))
              (response/not-found {:error (str "Tuntematon välimuisti " cache)})))))
      (api/POST "/remove/:cache/:key" {session :session}
        :path-params [cache :- s/Str
                      key :- s/Str]
        :summary "Remove an entry from cache map"
        (superuser-only
          session audit-logger {:cache cache :cacheKey key} audit-log/operation-delete
          {:attempted-operation "remove-cache-entry"}
          (fn []
            (if-let [dep (get dependencies (keyword (str cache "-cache")))]
              (do (cache/remove-from dep key)
                  (response/ok {}))
              (response/not-found {:error (str "Tuntematon välimuisti " cache)})))))
      (api/POST "/haku/:haku-oid/clear" {session :session}
        :path-params [haku-oid :- s/Str]
        :summary "Remove haku, hakukohde and form cache entries related to haku"
        (superuser-only
          session audit-logger {:hakuOid haku-oid} audit-log/operation-delete
          {:attempted-operation "clear-haku-caches"}
          (fn []
            (tarjonta/clear-haku-caches tarjonta-service haku-oid)
            (hakija-form-service/clear-form-by-haku-oid-str-cache
              (:form-by-haku-oid-str-cache dependencies)
              haku-oid
              [:hakija])
            (hakija-form-service/clear-form-by-haku-oid-str-cache
              (:form-by-haku-oid-str-cache dependencies)
              haku-oid
              [:virkailija])
            (response/ok {})))))

    (api/GET "/haut" {session :session}
      :query-params [{show-hakukierros-paattynyt :- s/Bool false}]
      :summary "List haku and hakukohde information found for applications stored in system"
      :return ataru-schema/Haut
      (ok (haku-service/get-haut ohjausparametrit-service
                                 organization-service
                                 tarjonta-service
                                 suoritus-service
                                 application-service
                                 get-haut-cache
                                 session
                                 show-hakukierros-paattynyt)))

    (api/GET "/haku" {session :session}
      :query-params [{haku-oid :- s/Str nil}
                     {hakukohde-oid :- s/Str nil}]
      :summary "List haku and hakukohde information found for applications stored in system"
      :return ataru-schema/Haut
      (let [haku-oid (or haku-oid (:haku-oid (tarjonta/get-hakukohde tarjonta-service hakukohde-oid)))]
        (if (some? haku-oid)
          (-> {:tarjonta-haut    {}
               :direct-form-haut {}
               :haut             {haku-oid (tarjonta/get-haku tarjonta-service haku-oid)}
               :hakukohteet      (->> (tarjonta/hakukohde-search
                                        tarjonta-service
                                        haku-oid
                                        nil)
                                      (map (fn [{hakukohde-oid :oid :as hakukohde}]
                                             (assoc
                                               hakukohde
                                               :selection-state-used
                                               (hakukohde-store/selection-state-used-in-hakukohde? hakukohde-oid))))
                                      (util/group-by-first :oid))
               :hakukohderyhmat  (util/group-by-first :oid (organization-service/get-hakukohde-groups organization-service))}
              response/ok
              (response/header "Cache-Control" "public, max-age=300"))
          (response/bad-request))))

    (api/context "/suorituspalvelu" []
      :tags ["suorituspalvelu-api"]
      (api/GET "/hakemus/:application-key/avainarvot" {session :session}
        :path-params [application-key :- s/Str]
        :summary "Palauttaa hakemuksen valintojen käyttämät avainarvot"
        :return ataru-schema/PohjakoulutusResponse
        (if (access-controlled-application/applications-access-authorized-including-opinto-ohjaaja?
              organization-service tarjonta-service suoritus-service session [application-key] [:view-applications :edit-applications])
          (letfn [(get-koodi-label [koodi-uri version koodi-value]
                    (->> (koodisto/get-koodisto-options koodisto-cache koodi-uri version false)
                         (filter #(= koodi-value (:value %)))
                         first
                         :label))]
            (let [avainarvot (suoritus-service/hakemuksen-avainarvot suoritus-service application-key)]
              (response/ok
                (pohjakoulutus-toinen-aste/pohjakoulutus-for-application get-koodi-label avainarvot))))
          (response/unauthorized))))

    (api/context "/valintalaskentakoostepalvelu" []
      :tags ["valintalaskentakoostepalvelu-api"]
      (api/GET "/valintaperusteet/hakukohde/:hakukohde-oid/kayttaa-valintalaskentaa" {session :session}
        :path-params [hakukohde-oid :- s/Str]
        :return ataru-schema/KayttaaValintalaskentaaResponse
        :summary "Tarkistaa valintalaskentakoostepalvelusta käyttääkö annettu hakukohde valintalaskentaa"
        (let [valintalaskenta-enabled? (:kayttaaValintalaskentaa
                                         (valintalaskentakoostepalvelu/hakukohde-uses-valintalaskenta? valintalaskentakoostepalvelu-service
                                                                                                       hakukohde-oid))]
          (response/ok {:hakukohde-oid   hakukohde-oid
                        :valintalaskenta valintalaskenta-enabled?})))

      (api/GET "/harkinnanvaraisuus/hakemus/:application-key" {session :session}
        :path-params [application-key :- s/Str]
        :return [ataru-schema/HakutoiveHarkinnanvaraisuudella]
        :summary "Tarkistaa valintalaskentakoostepalvelusta annetun hakemuksen hakukohteiden harkinnanvaraisuuden"
        (if (access-controlled-application/applications-access-authorized-including-opinto-ohjaaja?
              organization-service tarjonta-service suoritus-service session [application-key] [:view-applications :edit-applications])
          (let [hakemukset-harkinnanvaraisuudella (suoritus-service/hakemusten-harkinnanvaraisuus-suorituspalvelusta suoritus-service [application-key])
                hakutoiveet-harkinnanvaraisuudella (get-in hakemukset-harkinnanvaraisuudella [application-key :hakutoiveet])]
            (response/ok hakutoiveet-harkinnanvaraisuudella))
          (response/unauthorized))))

    (api/context "/maksut" []
      :tags ["maksut-api"]
      (api/GET "/list/:application-key" {session :session}
        :path-params [application-key :- s/Str]
        :return maksut-schema/Laskut
        :summary "Listaa hakemukseen liittyvät maksut"
        (if-let [list (maksut-protocol/list-laskut-by-application-key maksut-service application-key)]
          (response/ok list)
          (response/not-found
              {:error (str "Hakemukseen " application-key " liittyvien laskujen listaus epäonnistui")})))

      (api/GET "/kuitti/:order-id" {session :session}
        :path-params [order-id :- s/Str]
        :summary "Lataa maksuun liittyvän kuitin"
        (if-let [resp (maksut-protocol/download-receipt maksut-service order-id)]
          (-> (ok (:body resp))
              (header "Content-Disposition" (str "attachment; filename=\"" order-id ".html\"")))
          (not-found {:error (str "Kuittia ei löytynyt annetulla viitteellä")})))

      (api/POST "/resend-maksu-link" {session :session}
        :body [input maksut-schema/TutuProcessingEmailRequest]
        :return ataru-schema/Event
        :summary "Uudelleenlähettää maksu-linkin sähköpostilla käyttäjälle"
        (let [{:keys [application-key locale]} input
              secret (->> (maksut-protocol/list-laskut-by-application-key maksut-service application-key)
                          (filter #(= (:status %) :active))
                          first
                          :secret)
              payment-url (url-helper/resolve-url :maksut-service.hakija-get-by-secret secret locale)]
          (log/info "Sending Maksut-link email again")
          (if secret
            (if-let [resend-event (application-service/send-modify-application-link-email
                                   application-service
                                   attachment-deadline-service
                                   application-key
                                   payment-url
                                   session)]
              (do
                (log-link-resent audit-logger session application-key "maksu")
                (response/ok resend-event))
              (response/bad-request))
            (response/not-found
              {:error (str "Hakemukseen " application-key " liittyviä laskuja ei löydy")}))))

      (api/POST "/hakemusmaksu/email/laheta/:hakemus-oid" {session :session}
        :path-params [hakemus-oid :- s/Str]
        :summary "Lähettää uudestaan hakemusmaksusähköpostin"
        (if (access-controlled-application/applications-access-authorized? organization-service tarjonta-service session [hakemus-oid] [:edit-applications])
          (do
            (kk-application-payment-status-updater-job/resend-payment-email job-runner hakemus-oid session)
            (audit-log/log audit-logger
                           {:new       {:email-type "hakemusmaksu"}
                            :id        {:applicationOid hakemus-oid}
                            :session   session
                            :operation audit-log/operation-new})
            (response/ok {:events (application-service/get-application-events organization-service hakemus-oid)}))
          (response/unauthorized)))

      (api/POST "/maksupyynto" {session :session}
        :body [input maksut-schema/LaskuCreate]
        :summary "Välittää maksunluonti-pyynnön Maksut -palvelulle"

        ;; Maksupyynnön on aina liityttävä johonkin hakemukseen. Tarkistetaan hakemuksen olemassaolo
        ;; erikseen, koska muuten käyttöoikeustarkistuksen every? menee läpi tyhjänä ja maksupyyntö
        ;; luodaan maksut-palveluun.
        (cond
          (empty? (application-store/applications-authorization-data [(:reference input)]))
          (response/not-found {:error (str "Hakemusta " (:reference input) " ei löytynyt")})

          (not (access-controlled-application/applications-access-authorized?
                 organization-service tarjonta-service session
                 [(:reference input)] [:edit-applications]))
          (response/unauthorized {:error (str "Hakemuksen "
                                              (:reference input)
                                              " käsittely ei ole sallittu")})

          :else
          (let [{:keys [reference locale message origin metadata]} input
                lasku-input  (-> input
                                 (dissoc :message)
                                 (dissoc :locale))
                invoice      (maksut-protocol/create-paatos-lasku maksut-service lasku-input)
                secret       (:secret invoice)
                lang         (or locale "fi")
                payment-url  (url-helper/resolve-url :maksut-service.hakija-get-by-secret secret lang)
                amount       (bigdec (:amount invoice))
                vat          (when (:vat invoice) (bigdec (:vat invoice)))
                total-amount (if vat
                               (+ amount (* amount (/ vat 100)))
                               amount)]

            (audit-log/log audit-logger
                           {:new       {:origin   origin
                                        :amount   (str total-amount)
                                        :vat      (some-> vat str)
                                        :due-date (:due_date invoice)
                                        :lang     lang}
                            ;; Target-kentät ovat merkkijonoja
                            :id        {:applicationOid reference
                                        :orderId        (some-> (:order_id invoice) str)}
                            :session   session
                            :operation audit-log/operation-new})

            (let [result (application-service/payment-triggered-processing-state-change
                           application-service
                           session
                           reference
                           "decision-fee-outstanding"
                           {:origin origin
                            :message message
                            :lang lang
                            :form-name (get-in metadata [:form-name (keyword lang)])
                            :payment-url payment-url
                            :amount total-amount
                            :vat vat
                            :due-date (:due_date invoice)
                            :order-id-prefix (:order-id-prefix metadata)
                            :order-id (:order_id invoice)})]
              (log/warn "Review result" result)
              (response/ok result)))))

      (api/POST "/hakemusmaksu/bulk-state-change" {session :session}
        :body [input maksut-schema/BulkPaymentStateChange]
        :return maksut-schema/BulkPaymentStateChangeResult
        :summary "Korjaa erääntyneiden hakemusmaksujen tiloja. Vain OPH-pääkäyttäjälle."
        :description "Päivittää hakemusmaksun tilan annetuille hakemuksille. Vain 'overdue'- tai 'awaiting'-tilassa olevat hakemukset päivitetään; muut ohitetaan (poikkeuksena 'not-required', ks. alla). Vastauksessa 'updated' sisältää oikeasti päivittyneet avaimet ja 'skipped' ohitetut.

Tuetut tilamuutokset:
- state='not-required', reason='eu-citizen' tai 'exemption-field': poistaa laskun. Päivittää myös olemassa olevan 'not-required'-tilan reason-kentän. due-date ei käytössä.
- state='ok-by-proxy': merkitsee laskun mitätöidyksi. reason- ja due-date-kenttiä ei käytetä.
- state='awaiting', due-date='YYYY-MM-DD': siirtää eräpäivää eteenpäin. reason ei käytössä.

Huom: Massakorjaus ei ole atominen. Jos kutsu maksut-palveluun epäonnistuu, heitetään poikkeus ja manuaalinen korjaustoimenpide maksut-palveluun voi olla tarpeen."
        (if (get-in session [:identity :superuser])
          (let [{:keys [application-keys state reason due-date]} input]
            (response/ok
              (kk-application-payment/bulk-change-overdue-payment-state
                maksut-service application-keys state reason due-date session audit-logger)))
          (response/unauthorized {}))))

    (api/context "/tulos-service" []
      :tags ["tulos-service-api"]

      (api/GET "/haku/:haku-oid/hakemus/:hakemus-oid" {session :session}
        :path-params [haku-oid :- s/Str hakemus-oid :- s/Str]
        :return s/Any
        :summary "Hakee hakemuksen tulokset valinnoista"
        (if (access-controlled-application/applications-access-authorized-including-opinto-ohjaaja?
              organization-service tarjonta-service suoritus-service session [hakemus-oid] [:valinnat-valilehti])
          (let [haku (tarjonta/get-haku tarjonta-service haku-oid)
                superuser? (user-rights/is-super-user? session)]
            (if (vls/valinnan-tuloksien-hakeminen-sallittu? valinta-laskenta-service superuser? haku)
              (if-let [tulokset (vls/hakemuksen-tulokset valinta-laskenta-service haku-oid hakemus-oid)]
                (ok tulokset)
                (not-found))
              (response/unauthorized {:error "Valinnan tulokset kesken"})))
          (response/unauthorized {:error "Unauthorized"}))))

    (api/context "/valintaperusteet" []
      :tags ["valintaperusteet-api"]

      (api/GET "/valintatapajono/:oid" {session :session}
        :path-params [oid :- s/Str]
        :return valintaperusteet-client/Valintatapajono
        :summary "Hae valintatapajonon tiedot"
        (if-let [jono (valintaperusteet/valintatapajono valintaperusteet-service oid)]
          (response/ok jono)
          (response/not-found))))

    (api/context "/koodisto" []
      :tags ["koodisto-api"]
      (api/GET "/:koodisto-uri/:version" {session :session}
        :path-params [koodisto-uri :- s/Str version :- Long]
        :query-params [allow-invalid :- s/Bool]
        :return s/Any
        (let [koodi-options (koodisto/get-koodisto-options
                              koodisto-cache
                              koodisto-uri
                              version
                              allow-invalid)]
          (ok koodi-options))))

    (api/context "/organization" []
      :tags ["organization-api"]
      (api/GET "/hakukohderyhmat" []
        :return [ataru-schema/Hakukohderyhma]
        (->
          (organization-service/get-hakukohde-groups organization-service)
          ok
          (header "Cache-Control" "public, max-age=300")))

      (api/GET "/user-organizations" {session :session}
        :query-params [{query :- s/Str nil}
                       organizations :- s/Bool
                       hakukohde-groups :- s/Bool
                       {lahtokoulu-only :- s/Bool false}
                       results-page :- s/Int]
        (ok (organization-selection/query-organization
              organization-service
              session
              query
              {:include-organizations?    organizations
               :include-hakukohde-groups? hakukohde-groups
               :lahtokoulu-only?          lahtokoulu-only}
              results-page)))

      (api/POST "/user-organization/:oid" {session :session}
        :path-params [oid :- s/Str]
        :query-params [{rights :- [user-rights/Right] nil}]
        ;; Organisaation valinta vain kaventaa toimivaltaa, ei laajenna sitä.
        ;; rights-parametri huomioidaan ainoastaan pääkäyttäjän haarassa
        ;; (organization_selection.clj:54-56), ja pääkäyttäjällä on jo kaikki oikeudet; muille
        ;; palautetaan organisaatio suoraan istunnon omista organisaatioista. Lisäksi
        ;; session-organizations/filter-orgs-for-rights tarkistaa muiden kuin pääkäyttäjien
        ;; organisaatiot uudelleen istuntoa vasten.
        (if-let [selected-organization (organization-selection/select-organization organization-service session oid rights)]
          (-> (ok selected-organization)
              (assoc :session (assoc session :selected-organization selected-organization)))
          (bad-request {})))

      (api/DELETE "/user-organization" {session :session}
        (-> (ok {})
            (assoc :session (dissoc session :selected-organization)))))

    (api/context "/tarjonta" []
      :tags ["tarjonta-api"]
      (api/GET "/haku" []
        :query-params [form-key :- (api/describe s/Str "Form key")]
        :return [ataru-schema/Haku]
        (-> (tarjonta/hakus-by-form-key tarjonta-service form-key)
            response/ok
            (header "Cache-Control" "public, max-age=300")))
      (api/GET "/haku/:oid" []
        :path-params [oid :- (api/describe s/Str "Haku OID")]
        :return ataru-schema/Haku
        (if-let [haku (tarjonta/get-haku tarjonta-service oid)]
          (-> (response/ok haku)
              (header "Cache-Control" "public, max-age=300"))
          (internal-server-error {:error "Internal server error"})))
      (api/GET "/hakukohde" []
        :query-params [organizationOid :- (api/describe s/Str "Organization OID")
                       hakuOid :- (api/describe s/Str "Haku OID")]
        :return [ataru-schema/HakukohdeSearchResult]
        (-> (tarjonta/hakukohde-search
              tarjonta-service
              hakuOid
              organizationOid)
            ok
            (header "Cache-Control" "public, max-age=300"))))

    (api/context "/files" []
      :tags ["files-api"]
      (api/GET "/metadata" []
        :query-params [key :- (api/describe [s/Str] "File key")]
        :summary "Get metadata for one or more files"
        :return [ataru-schema/File]
        (if-let [resp (file-store/get-metadata liiteri-cas-client key)]
          (ok resp)
          (not-found)))
      (api/POST "/metadata" []
        :body-params [keys :- (api/describe [s/Str] "File keys")]
        :summary "Get metadata for one or more files"
        :return [ataru-schema/File]
        (if-let [resp (file-store/get-metadata liiteri-cas-client keys)]
          (ok resp)
          (not-found)))
      (api/GET "/content/:key" []
        :path-params [key :- (api/describe s/Str "File key")]
        :summary "Download a file"
        (if-let [resp (file-store/get-metadata liiteri-cas-client [key])]
          (let [metadata            (first resp)
                content-type        (:content-type metadata)
                content-disposition (:content-disposition metadata)
                file-url            (temp-file-store/signed-download-url temp-file-store key content-type content-disposition)]
            (redirect file-url))
          (not-found)))
      (api/POST "/zip" []
        :form-params [keys :- s/Str
                      {CSRF :- s/Str nil}]
        :summary "Download files as a ZIP archive"
        (let [keys (json/parse-string keys)]
          (->
            (ring-util/response
              (ring-io/piped-input-stream
                (fn [out] (file-store/get-file-zip liiteri-cas-client keys out))))
            (header "Content-Disposition" (str "attachment; filename=" "attachments.zip"))))))

    (api/context "/statistics" []
      :tags ["statistics-api"]
      (api/GET "/applications/:time-period" []
        :path-params [time-period :- (api/describe (s/enum "month" "week" "day") "One of: month, week, day")]
        :summary "Get info about number of submitted applications for past time period"
        (ok (statistics-service/get-application-stats
              statistics-month-cache
              statistics-week-cache
              statistics-day-cache
              (keyword time-period)))))

    (api/POST "/checkpermission" []
      :body [dto ataru-schema/PermissionCheckDto]
      :return ataru-schema/PermissionCheckResponseDto
      (ok (permission-check/check tarjonta-service dto)))

    (api/context "/rajaavat-hakukohderyhmat" []
      :tags ["rajaavat-hakukohderyhmat"]
      (api/GET "/:haku-oid" {session :session}
        :summary "Get configurations for rajaavat hakukohderyhmät in given haku"
        :path-params [haku-oid :- (api/describe s/Str "Haku OID")]
        :return [ataru-schema/RajaavaHakukohderyhma]
        (let [{:keys [ryhmat last-modified]} (hakukohderyhmat/rajaavat-hakukohderyhmat haku-oid)]
          (cond-> (response/ok ryhmat)
                  (some? last-modified)
                  (response/header "Last-Modified"
                                   (format-last-modified last-modified)))))
      (api/PUT "/:haku-oid/ryhma/:hakukohderyhma-oid" {session :session}
        :summary "Set configuration for rajaava hakukohderyhmä in given haku"
        :path-params [haku-oid :- (api/describe s/Str "Haku OID")
                      hakukohderyhma-oid :- (api/describe s/Str "Hakukohderyhmä OID")]
        :header-params [{if-unmodified-since :- s/Str nil}
                        {if-none-match :- s/Str nil}]
        :body [ryhma ataru-schema/RajaavaHakukohderyhma]
        :return ataru-schema/RajaavaHakukohderyhma
        (try
          (let [if-unmodified-since (if (= "*" if-none-match)
                                      nil
                                      (parse-if-unmodified-since if-unmodified-since))
                put                 (fn []
                                      (if-let [{:keys [ryhma last-modified]}
                                               (if (some? if-unmodified-since)
                                                 (hakukohderyhmat/update-rajaava-hakukohderyhma
                                                   ryhma
                                                   if-unmodified-since)
                                                 (hakukohderyhmat/insert-rajaava-hakukohderyhma
                                                   ryhma))]
                                        (do
                                          ;; Kohde otetaan tallennetulta riviltä, ei polkuparametreista:
                                          ;; kysely kohdistuu rungon haku-oid/hakukohderyhma-oid-kenttiin,
                                          ;; eikä reitti vaadi niiden vastaavan polkua.
                                          (log-hakukohderyhma-config
                                            audit-logger session
                                            (:haku-oid ryhma) (:hakukohderyhma-oid ryhma)
                                            (if (some? if-unmodified-since)
                                              audit-log/operation-modify
                                              audit-log/operation-new)
                                            {:raja (:raja ryhma)})
                                          (response/header (response/ok ryhma)
                                                           "Last-Modified" (format-last-modified last-modified)))
                                        (response/conflict {:error (if (some? if-unmodified-since)
                                                                     (str "Hakukohderyhma modified since " if-unmodified-since)
                                                                     "Hakukohderyhma exists")})))]
            (session-orgs/run-org-authorized
              session
              organization-service
              [:form-edit]
              #(response/unauthorized {:error "Unauthorized"})
              (fn [_] (put))
              put))
          (catch IllegalArgumentException e
            (response/bad-request {:error (.getMessage e)}))))
      (api/DELETE "/:haku-oid/ryhma/:hakukohderyhma-oid" {session :session}
        :summary "Delete configuration of rajaava hakukohderyhmä in given haku"
        :path-params [haku-oid :- (api/describe s/Str "Haku OID")
                      hakukohderyhma-oid :- (api/describe s/Str "Hakukohderyhmä OID")]
        :return ataru-schema/RajaavaHakukohderyhma
        (let [delete (fn []
                       ;; Poistokysely palauttaa muuttuneiden rivien määrän, joten merkintä
                       ;; syntyy vain kun jotain oikeasti poistettiin.
                       (when (pos? (hakukohderyhmat/delete-rajaava-hakukohderyhma
                                     haku-oid
                                     hakukohderyhma-oid))
                         (log-hakukohderyhma-config
                           audit-logger session haku-oid hakukohderyhma-oid
                           audit-log/operation-delete
                           {:deleted true}))
                       (response/no-content))]
          (session-orgs/run-org-authorized
            session
            organization-service
            [:form-edit]
            #(response/unauthorized {:error "Unauthorized"})
            (fn [_] (delete))
            delete))))

    (api/context "/priorisoivat-hakukohderyhmat" []
      :tags ["priorisoivat-hakukohderyhmat"]
      (api/GET "/:haku-oid" {session :session}
        :summary "Get configurations for priorisoivat hakukohderyhmät in given haku"
        :path-params [haku-oid :- (api/describe s/Str "Haku OID")]
        :return [priorisoiva-hakukohderyhma-schema/PriorisoivaHakukohderyhma]
        (let [{:keys [ryhmat last-modified]} (hakukohderyhmat/priorisoivat-hakukohderyhmat
                                               tarjonta-service
                                               haku-oid)]
          (cond-> (response/ok ryhmat)
                  (some? last-modified)
                  (response/header "Last-Modified"
                                   (format-last-modified last-modified)))))
      (api/PUT "/:haku-oid/ryhma/:hakukohderyhma-oid" {session :session}
        :summary "Set configuration for priorisoiva hakukohderyhmä in given haku"
        :path-params [haku-oid :- (api/describe s/Str "Haku OID")
                      hakukohderyhma-oid :- (api/describe s/Str "Hakukohderyhmä OID")]
        :header-params [{if-unmodified-since :- s/Str nil}
                        {if-none-match :- s/Str nil}]
        :body [ryhma priorisoiva-hakukohderyhma-schema/PriorisoivaHakukohderyhma]
        :return priorisoiva-hakukohderyhma-schema/PriorisoivaHakukohderyhma
        (try
          (let [if-unmodified-since (if (= "*" if-none-match)
                                      nil
                                      (parse-if-unmodified-since if-unmodified-since))
                put                 (fn []
                                      (if-let [{:keys [ryhma last-modified]}
                                               (if (some? if-unmodified-since)
                                                 (hakukohderyhmat/update-priorisoiva-hakukohderyhma
                                                   ryhma
                                                   if-unmodified-since)
                                                 (hakukohderyhmat/insert-priorisoiva-hakukohderyhma
                                                   ryhma))]
                                        (do
                                          ;; Prioriteettilista voi olla pitkä, joten merkintään
                                          ;; kirjataan vain sen koko, ei koko järjestystä.
                                          ;; Kohde otetaan tallennetulta riviltä, ei polkuparametreista:
                                          ;; kysely kohdistuu rungon haku-oid/hakukohderyhma-oid-kenttiin,
                                          ;; eikä reitti vaadi niiden vastaavan polkua.
                                          (log-hakukohderyhma-config
                                            audit-logger session
                                            (:haku-oid ryhma) (:hakukohderyhma-oid ryhma)
                                            (if (some? if-unmodified-since)
                                              audit-log/operation-modify
                                              audit-log/operation-new)
                                            {:prioriteetti-count (count (:prioriteetit ryhma))})
                                          (response/header (response/ok ryhma)
                                                           "Last-Modified" (format-last-modified last-modified)))
                                        (response/conflict {:error (if (some? if-unmodified-since)
                                                                     (str "Hakukohderyhma modified since " if-unmodified-since)
                                                                     "Hakukohderyhma exists")})))]
            (session-orgs/run-org-authorized
              session
              organization-service
              [:form-edit]
              #(response/unauthorized {:error "Unauthorized"})
              (fn [_] (put))
              put))
          (catch IllegalArgumentException e
            (response/bad-request {:error (.getMessage e)}))))
      (api/DELETE "/:haku-oid/ryhma/:hakukohderyhma-oid" {session :session}
        :summary "Delete configuration of priorisoiva hakukohderyhmä in given haku"
        :path-params [haku-oid :- (api/describe s/Str "Haku OID")
                      hakukohderyhma-oid :- (api/describe s/Str "Hakukohderyhmä OID")]
        :return priorisoiva-hakukohderyhma-schema/PriorisoivaHakukohderyhma
        (let [delete (fn []
                       (when (pos? (hakukohderyhmat/delete-priorisoiva-hakukohderyhma
                                     haku-oid
                                     hakukohderyhma-oid))
                         (log-hakukohderyhma-config
                           audit-logger session haku-oid hakukohderyhma-oid
                           audit-log/operation-delete
                           {:deleted true}))
                       (response/no-content))]
          (session-orgs/run-org-authorized
            session
            organization-service
            [:form-edit]
            #(response/unauthorized {:error "Unauthorized"})
            (fn [_] (delete))
            delete))))

    (api/context "/external" []
      :tags ["external-api"]
      (api/GET "/omatsivut/applications/:person-oid" {session :session}
        :summary "Get latest versions of every application belonging to a user with given person OID"
        :path-params [person-oid :- (api/describe s/Str "Person OID")]
        :query-params [{with-haku-aika :- s/Bool false}]
        :return [ataru-schema/OmatsivutApplication]
        (if-let [applications (application-service/omatsivut-applications
                                application-service
                                session
                                person-oid
                                with-haku-aika)]
          (response/ok applications)
          (response/unauthorized {:error "Unauthorized"})))

      (api/GET "/onr/applications/:person-oid" {session :session}
        :path-params [person-oid :- (api/describe s/Str "Person OID")]
        :return [ataru-schema/OnrApplication]
        (if-let [applications (access-controlled-application/onr-applications
                                organization-service
                                session
                                [person-oid])]
          (response/ok applications)
          (response/unauthorized {:error "Unauthorized"})))

      (api/POST "/onr/applications" {session :session}
        :body [person-oids [s/Str]]
        :return [ataru-schema/OnrApplication]
        (if (or (empty? person-oids) (> (count person-oids) 1000))
          (response/bad-request {:error "Nonempty list of person oids is required and maximum amount of person oids is 1000"})
          (if-let [applications (access-controlled-application/onr-applications
                                organization-service
                                session
                                person-oids)]
          (response/ok applications)
          (response/unauthorized {:error "Unauthorized"}))))

      (api/POST "/suoritusrekisteri" {session :session}
        :summary "Applications for suoritusrekisteri"
        :body-params [{hakuOid :- s/Str nil}
                      {hakukohdeOids :- [s/Str] nil}
                      {hakijaOids :- [s/Str] nil}
                      {modifiedAfter :- s/Str nil}
                      {offset :- s/Str nil}]
        :return {:applications            [ataru-schema/HakurekisteriApplication]
                 (s/optional-key :offset) s/Str}
        (cond (every? nil? [hakuOid (seq hakukohdeOids) (seq hakijaOids) modifiedAfter])
              (response/bad-request {:error "No query parameter given"})
              (session-orgs/run-org-authorized
                session
                organization-service
                [:view-applications :edit-applications]
                (fn [] true)
                (fn [oids] (not (contains? oids organization-client/oph-organization)))
                (fn [] false))
              (response/unauthorized {:error "Unauthorized"})
              :else
              (response/ok
                (application-service/suoritusrekisteri-applications
                  application-service
                  hakuOid
                  hakukohdeOids
                  hakijaOids
                  modifiedAfter
                  offset))))

      (api/POST "/suoritusrekisteri/henkilot" {session :session}
        :summary "Personoid and hetu from applications"
        :body-params [{hakuOid :- s/Str nil}
                      {hakukohdeOids :- [s/Str] nil}
                      {offset :- s/Str nil}]
        :return {:applications            [ataru-schema/ApplicationPersonInfo]
                 (s/optional-key :offset) s/Str}
        (cond (every? nil? [hakuOid (seq hakukohdeOids)])
              (response/bad-request {:error "No query parameter given"})
              (session-orgs/run-org-authorized
                session
                organization-service
                [:view-applications :edit-applications]
                (fn [] true)
                (fn [oids] (not (contains? oids organization-client/oph-organization)))
                (fn [] false))
              (response/unauthorized {:error "Unauthorized"})
              :else
              (response/ok
                (application-service/suoritusrekisteri-person-info
                  application-service
                  hakuOid
                  hakukohdeOids
                  offset))))

      (api/POST "/suoritusrekisteri/haku/:haku-oid/toinenaste" {session :session}
        :summary "Toisen asteen hakemukset for suoritusrekisteri"
        :path-params [haku-oid :- (api/describe s/Str "Haun OID")]
        :body-params [{hakukohdeOids :- [s/Str] nil}
                      {hakijaOids :- [s/Str] nil}
                      {modifiedAfter :- s/Str nil}
                      {offset :- s/Str nil}]
        :return {:applications [ataru-schema/HakurekisteriApplicationToinenAste]
                 (s/optional-key :offset) s/Str}
        (cond (clojure.string/blank? haku-oid)
              (response/bad-request {:error "No haku-oid path parameter given"})
              (session-orgs/run-org-authorized
                session
                organization-service
                [:view-applications :edit-applications]
                (fn [] true)
                (fn [oids] (not (contains? oids organization-client/oph-organization)))
                (fn [] false))
              (response/unauthorized {:error "Unauthorized"})
              :else
              (response/ok
                (application-service/suoritusrekisteri-toinenaste-applications
                  application-service
                  (:form-by-haku-oid-str-cache dependencies)
                  haku-oid
                  hakukohdeOids
                  hakijaOids
                  modifiedAfter
                  offset))))

      (api/GET "/applications" {session :session}           ;; deprecated, use /valinta-tulos-service
        :summary "Get the latest versions of applications in haku or hakukohde or by oids."
        :query-params [{hakuOid :- s/Str nil}
                       {hakukohdeOid :- s/Str nil}
                       {hakemusOids :- [s/Str] nil}]
        :return [ataru-schema/VtsApplication]
        (if (and (nil? hakuOid)
                 (nil? hakemusOids))
          (response/bad-request {:error "No haku or application oid provided."})
          (if-let [applications (access-controlled-application/external-applications
                                  organization-service
                                  tarjonta-service
                                  session
                                  hakuOid
                                  hakukohdeOid
                                  hakemusOids)]
            (response/ok applications)
            (response/unauthorized {:error "Unauthorized"}))))

      (api/POST "/valinta-tulos-service" {session :session}
        :summary "Applications for valinta-tulos-service"
        :body-params [{hakuOid :- s/Str nil}
                      {hakukohdeOid :- s/Str nil}
                      {hakemusOids :- [s/Str] nil}
                      {offset :- s/Str nil}
                      {includeYhteystiedot :- s/Bool false}]
        :return {:applications            [{:oid                              s/Str
                                            :hakuOid                          s/Str
                                            :hakukohdeOids                    [s/Str]
                                            :henkiloOid                       s/Str
                                            :asiointikieli                    s/Str
                                            :email                            s/Str
                                            :jattoAjanhetki                   (s/maybe s/Str)
                                            (s/optional-key :lahiosoite)       (s/maybe s/Str)
                                            (s/optional-key :postinumero)      (s/maybe s/Str)
                                            (s/optional-key :postitoimipaikka) (s/maybe s/Str)
                                            (s/optional-key :puhelinnumero)    (s/maybe s/Str)
                                            :paymentObligations               {s/Keyword s/Str}}]
                 (s/optional-key :offset) s/Str}
        (cond (and (nil? hakuOid) (nil? hakukohdeOid) (nil? (seq hakemusOids)))
              (response/bad-request {:error "No query parameter given"})
              (session-orgs/run-org-authorized
                session
                organization-service
                [:view-applications :edit-applications]
                (fn [] true)
                (fn [oids] (not (contains? oids organization-client/oph-organization)))
                (fn [] false))
              (response/unauthorized {:error "Unauthorized"})
              :else
              (response/ok
                (application-service/valinta-tulos-service-applications
                  application-service
                  hakuOid
                  hakukohdeOid
                  hakemusOids
                  offset
                  includeYhteystiedot))))

      (api/GET "/valinta-ui" {session :session}
        :summary "Applications for valinta-ui"
        :query-params [{hakuOid :- s/Str nil}
                       {hakukohdeOid :- s/Str nil}
                       {hakemusOids :- [s/Str] nil}
                       {name :- s/Str nil}
                       {henkilotunnus :- s/Str nil}
                       {henkiloOid :- s/Str nil}]
        :return [ataru-schema/ValintaUiApplication]
        (if-let [queries (cond-> []
                                 (some? hakuOid)
                                 (conj (application-service/->haku-query
                                         hakuOid))
                                 (some? hakukohdeOid)
                                 (conj (application-service/->hakukohde-query
                                         tarjonta-service
                                         hakukohdeOid
                                         false))
                                 (not-empty hakemusOids)
                                 (conj (application-service/->application-oids-query
                                         hakemusOids))
                                 (some? name)
                                 (conj (application-service/->name-query
                                         name))
                                 (some? henkilotunnus)
                                 (conj (application-service/->ssn-query henkilotunnus))
                                 (some? henkiloOid)
                                 (conj (application-service/->person-oid-query henkiloOid))
                                 true
                                 seq)]
          (if-let [applications (application-service/valinta-ui-applications
                                  application-service
                                  session
                                  (reduce application-service/->and-query queries))]
            (response/ok applications)
            (response/unauthorized {:error "Unauthorized"}))
          (response/bad-request {:error "No query parameters given"})))

      (api/GET "/persons" {session :session}                ;; deprecated, use /valinta-tulos-service
        :summary "Get application-oid <-> person-oid mapping for haku or hakukohdes"
        :query-params [hakuOid :- s/Str
                       {hakukohdeOids :- [s/Str] nil}]
        :return {s/Str s/Str}
        (if-let [mapping (access-controlled-application/application-key-to-person-oid
                           organization-service
                           session
                           hakuOid
                           hakukohdeOids)]
          (response/ok mapping)
          (response/unauthorized {:error "Unauthorized"})))


      (api/POST "/valintalaskenta" {session :session}
        :summary "Get application answers for valintalaskenta"
        :query-params [{hakukohdeOid :- s/Str nil}
                       {harkinnanvaraisuustiedotHakutoiveille :- s/Bool false}
                       {salliYksiloimattomat :- s/Bool false}]
        :body [applicationOids [s/Str]]
        :return [ataru-schema/ValintaApplication]
        (if (and (nil? hakukohdeOid)
                 (empty? applicationOids))
          (response/bad-request {:error "Either hakukohdeOid or nonempty list of application oids is required"})
          (match (application-service/get-applications-for-valintalaskenta
                   application-service
                   (:form-by-haku-oid-str-cache dependencies)
                   session
                   hakukohdeOid
                   (not-empty applicationOids)
                   harkinnanvaraisuustiedotHakutoiveille)
                 {:unauthorized _}
                 (response/unauthorized {:error "Unauthorized"})
                 {:yksiloimattomat (_ :guard empty?)
                  :applications    applications}
                 (response/ok applications)
                 {:yksiloimattomat yksiloimattomat
                  :applications    applications}
                 (if (or salliYksiloimattomat (get-in config [:yksiloimattomat :allow] false))
                     (do (log/warn "Yksilöimättömiä hakijoita! Konffiarvo" (get-in config [:yksiloimattomat :allow] false) ", salliYksiloimattomat" salliYksiloimattomat)
                       (response/ok applications))
                   (response/conflict
                     {:error      "Yksilöimättömiä hakijoita"
                      :personOids yksiloimattomat})))))

      (api/POST "/valintalaskenta/application-oids" {session :session}
        :summary "Get all application oids from applications that are non-inactive and yksilöity"
        :body [hakukohdeOids [s/Str]]
        :return #{s/Str}
        (if (empty? hakukohdeOids)
          (response/bad-request {:error "List of hakukohde oids is required"})
          (match (application-service/get-application-oids-for-valintalaskenta
                   application-service
                   session
                   (not-empty hakukohdeOids))
                 {:unauthorized _}
                 (response/unauthorized {:error "Unauthorized"})
                 {:application-oids application-oids}
                 (response/ok application-oids))))

      (api/GET "/valintapiste" {session :session}
        :summary "Get application answers for Valintapiste Service"
        :query-params [hakuOid :- s/Str
                       {hakukohdeOid :- s/Str nil}]
        :return [ataru-schema/ValintapisteApplication]
        (if-let [applications (access-controlled-application/get-applications-for-valintapiste organization-service
                                                                                               session
                                                                                               hakuOid
                                                                                               hakukohdeOid)]
          (response/ok applications)
          (response/unauthorized {:error "Unauthorized"})))

      (api/POST "/siirtotiedosto" {session :session}
        :summary "Create siirtotiedostos containing appications and forms from a time period"
        :query-params [{modifiedAfter :- s/Str nil}
                       {modifiedBefore :- s/Str nil}]
        :return s/Any
        (if (or (nil? modifiedBefore)
                (nil? modifiedAfter))
          (response/bad-request {:error "Both modifiedAfter and modifiedBefore params are required!"})
          (if (boolean (-> session :identity :superuser))
            (let [params {:window-start modifiedAfter
                          :window-end   (or modifiedBefore (.format
                                                             (SimpleDateFormat. "yyyy-MM-dd'T'HH:mm:ssZZZ")
                                                             (Date.)))
                          :execution-uuid (str (UUID/randomUUID))}]
              (log/info "Siirtotiedosto params: " params)
              (let [combined-result (siirtotiedosto-service/siirtotiedosto-everything siirtotiedosto-service params)]
                (log/info "Siirtotiedosto result" combined-result)
                (match combined-result
                       {:success true}
                       (response/ok combined-result)        ;todo, what do we actually want to return here? Maybe some timestamp information at least.
                       {:success false}
                       (response/internal-server-error "Siirtotiedoston muodostamisessa meni jotain vikaan."))))
            (response/unauthorized "Vain rekisterinpitäjille!"))))

      (api/POST "/siirtotiedosto/hakemukset" {session :session}
        :summary "Create siirtotiedostos containing appications for a time period"
        :query-params [{modifiedAfter :- s/Str nil}
                       {modifiedBefore :- s/Str nil}]
        :return s/Any
        (if (or (nil? modifiedBefore)
                (nil? modifiedAfter))
          (response/bad-request {:error "Both modifiedAfter and modifiedBefore params are required!"})
          (if (boolean (-> session :identity :superuser))
            (let [siirtotiedosto-params {:window-start modifiedAfter
                                         :window-end   modifiedBefore
                                         :execution-uuid (str (UUID/randomUUID))}]
              (log/info "Siirtotiedosto params for applications: " siirtotiedosto-params)
              (let [{applications-success :success} (siirtotiedosto-service/siirtotiedosto-applications siirtotiedosto-service siirtotiedosto-params)]
                (log/info "Siirtotiedosto applications success" applications-success)
                (if applications-success
                  (response/ok {:success true})
                  (response/internal-server-error "Siirtotiedoston muodostamisessa meni jotain vikaan."))))
            (response/unauthorized "Vain rekisterinpitäjille!"))))

      (api/POST "/siirtotiedosto/lomakkeet" {session :session}
        :summary "Create siirtotiedostos containing forms for a time period"
        :query-params [{modifiedAfter :- s/Str nil}
                       {modifiedBefore :- s/Str nil}]
        :return s/Any
        (if (or (nil? modifiedBefore)
                (nil? modifiedAfter))
          (response/bad-request {:error "Both modifiedAfter and modifiedBefore params are required!"})
          (if (boolean (-> session :identity :superuser))
            (let [siirtotiedosto-params {:window-start modifiedAfter
                                         :window-end   modifiedBefore
                                         :execution-uuid (str (UUID/randomUUID))}]
              (log/info "Siirtotiedosto params for forms: " siirtotiedosto-params)
              (let [{forms-success :success} (siirtotiedosto-service/siirtotiedosto-forms siirtotiedosto-service siirtotiedosto-params)]
                (log/info "Siirtotiedosto forms success" forms-success)
                (if forms-success
                  (response/ok {:success true})
                  (response/internal-server-error "Siirtotiedoston muodostamisessa meni jotain vikaan."))))
            (response/unauthorized "Vain rekisterinpitäjille!"))))

      (api/POST "/siirtotiedosto/hakemukset/:haku-oid" {session :session}
        :summary "Create siirtotiedostos containing appications for haku"
        :path-params [haku-oid :- String]
        :return s/Any
        (if (nil? haku-oid)
          (response/bad-request {:error "Haku oid param required!"})
          (if (boolean (-> session :identity :superuser))
            (let [siirtotiedosto-params {:haku-oid     haku-oid
                                         :execution-uuid (str (UUID/randomUUID))}]
              (log/info "Siirtotiedosto params for haku: " siirtotiedosto-params)
              (let [{applications-success :success} (siirtotiedosto-service/siirtotiedosto-applications siirtotiedosto-service siirtotiedosto-params)]
                (log/info "Siirtotiedosto success" applications-success)
                (if applications-success
                  (response/ok {:success true})
                  (response/internal-server-error "Siirtotiedoston muodostamisessa meni jotain vikaan."))))
            (response/unauthorized "Vain rekisterinpitäjille!"))))

      (api/POST "/siirto" {session :session}
        :summary "Get applications for external systems"
        :query-params [{hakukohdeOid             :- s/Str nil}
                       {hakuOid                  :- s/Str nil}
                       {modifiedAfter            :- s/Str nil}
                       {returnInactivated        :- s/Bool false}
                       {withUnapprovedPayments   :- s/Bool false}
                       {salliYksiloimattomat   :- s/Bool false}]
        :body [applicationOids [s/Str]]
        :return [ataru-schema/SiirtoApplication]
        (if (and (nil? hakukohdeOid)
                 (nil? hakuOid)
                 (empty? applicationOids))
          (response/bad-request {:error "Either hakukohdeOid or nonempty list of application oids is required"})
          (match (application-service/siirto-applications
                   application-service
                   session
                   hakukohdeOid
                   hakuOid
                   (not-empty applicationOids)
                   modifiedAfter
                   returnInactivated
                   withUnapprovedPayments)
                 {:unauthorized _}
                 (response/unauthorized {:error "Unauthorized"})
                 {:yksiloimattomat (_ :guard empty?)
                  :applications    applications}
                 (response/ok applications)
                 {:yksiloimattomat yksiloimattomat
                  :applications    applications}
                 (if (or salliYksiloimattomat
                         (get-in config [:yksiloimattomat :allow] false))
                   (do (log/warn "Yksilöimättömiä hakijoita:" yksiloimattomat)
                       (response/ok applications))
                   (response/conflict
                     {:error      "Yksilöimättömiä hakijoita"
                      :personOids yksiloimattomat})))))

      (api/GET "/kouta/hakukohde/:hakukohde-oid" {session :session}
        :summary "get hakukohde info for kouta"
        :path-params [hakukohde-oid :- String]
        :return {:applicationCount s/Int}
        (if (nil? hakukohde-oid)
          (response/bad-request {:error "HakukohdeOid is required"})
          (if-let [response (application-service/kouta-application-count-for-hakukohde
                              application-service
                              session
                              hakukohde-oid)]
            (response/ok response)
            (response/unauthorized {:error "Unauthorized"}))))

      (api/GET "/kouta/haku/:haku-oid/hakukohde-ensisijainen-application-counts" {session :session}
        :summary "Return counts for ensisijainen applications for given haku, grouped by hakukohde oids"
        :path-params [haku-oid :- String]
        :return {s/Keyword s/Int}
        (if-let [result (application-service/get-ensisijainen-application-counts-for-haku application-service haku-oid)]
          (response/ok result)
          (response/bad-request)))

      (api/GET "/application-identifier/:application-identifier" {session :session}
        :summary "Get the application oid and person oid matching the
                  application identifier"
        :path-params [application-identifier :- s/Str]
        :return {:applicationOid s/Str
                 :personOid      s/Str}
        (if-let [application (some->> (application-service/unmask-application-key application-identifier)
                                      application-store/get-latest-application-by-key)]
          (response/ok {:applicationOid (:key application)
                        :personOid      (:person-oid application)})
          (response/not-found)))

      (api/context "/tutu" []
        :tags ["tutu-api"]
        (api/GET "/hakemus/:oid" {session :session}
          :summary "Get the tutu-applications with matching oid"
          :path-params [oid :- s/Str]
          :return s/Any
          (if-let [application (application-service/get-tutu-application application-service oid)]
            (response/ok application)
            (response/not-found)))

        (api/GET "/:application-key/changes" {session :session}
          :summary "Get changes made to a tutu-application in version x"
          :path-params [application-key :- s/Str]
          :return [s/Any]
          (if-let [result (application-service/get-tutu-application-version-changes
                            application-service
                            koodisto-cache
                            session
                            application-key)]
            (response/ok result)
            (response/unauthorized {:error (str "Tutu-hakemuksen "
                                                application-key
                                                " käsittely ei ole sallittu")})))

        (api/POST "/hakemukset" {session :session}
          :summary "Get tutu-applications by a list of OID:s"
          :body-params [hakemusOids :- [s/Str]]
          :return s/Any
          (if (empty? hakemusOids)
            (response/bad-request {:error "No application oids provided."})
            (response/ok (application-service/get-tutu-applications application-service hakemusOids))
          ))
      )
    )

    ;; Tiloja muuttavat VTS-reitit kirjaavat auditlokiin *yrityksen*, eivät lopputulosta:
    ;; varsinaisen muutoksen lokittaa VTS itse. Ataru kutsuu VTS:ää palvelutunnuksella
    ;; (virkailija_system.clj:125) eikä välitä loppukäyttäjän identiteettiä, joten VTS:n omasta
    ;; merkinnästä ei selviä kuka muutosta pyysi. Merkintä kirjoitetaan ennen kutsua, joten yritys
    ;; jää lokiin myös jos kutsu epäonnistuu, eikä VTS:n vastausta tarkisteta.
    (api/context "/valinta-tulos-service"  []
      :tags ["valinta-tulos-service-api"]
      (api/context "/valinnan-tulos" []
        (api/POST "/hakemus" {session :session}
          :summary "Applications for valinta-tulos-service"
          :body [hakemusOids [s/Str]]
          (cond (empty? hakemusOids)
                (response/bad-request {:error "No hakemusOids given"})
                (not (access-controlled-application/applications-access-authorized-including-opinto-ohjaaja?
                          organization-service tarjonta-service suoritus-service session hakemusOids [:view-applications :edit-applications]))
                (response/unauthorized {:error "Unauthorized"})
                :else
                (vts/valinnantulos-monelle-tilahistorialla valinta-tulos-service hakemusOids)
                ))

        (api/GET "/hakemus" {session :session}
          :summary "Valinnantulos for hakemus"
          :query-params [{hakemusOid :- s/Str nil}]
          (cond (nil? hakemusOid)
                (response/bad-request {:error "No query parameter given"})
                ; tämän toiminta pitää päivittää
                (not (access-controlled-application/application-view-authorized?
                       organization-service tarjonta-service suoritus-service session hakemusOid))
                (response/unauthorized {:error "Unauthorized"})
                :else
                (vts/valinnantulos-hakemukselle-tilahistorialla valinta-tulos-service hakemusOid)))

        (api/PATCH "/:valintatapajono-oid" {session :session}
          :summary "Patch valinnantulos"
          :path-params [{valintatapajono-oid :- s/Str nil}]
          :header-params [{if-unmodified-since :- s/Str nil}]
          :body [body s/Any]
          (cond (or (nil? valintatapajono-oid) (nil? if-unmodified-since) (or (nil? body) (empty? body)))
                (response/bad-request {:error "Missing parameters"})
                (not (access-controlled-application/applications-access-authorized-including-opinto-ohjaaja?
                       organization-service
                       tarjonta-service
                       suoritus-service
                       session
                       (map #(get-in % [:hakemusOid :s]) body)
                       [:edit-applications]))
                (response/unauthorized {:error "Unauthorized"})
                :else
                (let [hakemus-oids (mapv #(get-in % [:hakemusOid :s]) body)]
                  ;; Hakemus-oidit menevät :new-kenttään eivätkä :id:hen: lista on rajaamaton ja
                  ;; yhdistettynä yhdeksi Target-kentäksi se ylittäisi kentän kokorajan isossa
                  ;; massa-ajossa. :new:ssä unnest levittää ne omiksi poluikseen.
                  (audit-log/log audit-logger
                                 {:new       {:attempted-operation "change-kevyt-valinta-property"
                                              :hakemus-oids        hakemus-oids
                                              :hakemus-count       (count hakemus-oids)}
                                  :id        {:valintatapajonoOid valintatapajono-oid}
                                  :session   session
                                  :operation audit-log/operation-modify})
                  (vts/change-kevyt-valinta-property
                    valinta-tulos-service valintatapajono-oid body if-unmodified-since)))))

      (api/context "/hyvaksynnan-ehto" []
        (api/GET "/hakukohteessa/:hakukohde-oid/hakemus/:application-key" {session :session}
          :summary "Get hyvaksynnan-ehto hakukohteessa"
          :path-params [{hakukohde-oid :- s/Str nil}
                        {application-key :- s/Str nil}]
          (cond (or (nil? hakukohde-oid) (nil? application-key))
                (response/bad-request {:error "Missing parameters"})
                (not (access-controlled-application/application-view-authorized?
                       organization-service tarjonta-service suoritus-service session application-key))
                (response/unauthorized {:error "Unauthorized"})
                :else
                (vts/hyvaksynnan-ehto-hakukohteessa-hakemus
                  valinta-tulos-service hakukohde-oid application-key)))

        (api/PUT "/hakukohteessa/:hakukohde-oid/hakemus/:application-key" {session :session}
          :summary "Save hyvaksynnan-ehto hakukohteessa"
          :path-params [{hakukohde-oid :- s/Str nil}
                        {application-key :- s/Str nil}]
          :header-params [{if-unmodified-since :- s/Str nil}]
          :body [ehto s/Any]
          (cond (or (nil? hakukohde-oid) (nil? application-key) (or (nil? ehto) (empty? ehto)))
                (response/bad-request {:error "Missing parameters"})
                (not (access-controlled-application/application-edit-authorized?
                       organization-service tarjonta-service suoritus-service session application-key))
                (response/unauthorized {:error "Unauthorized"})
                :else
                (do
                  ;; Ilman if-unmodified-sinceä asiakas lähettää If-None-Match: *
                  ;; (valintatulosservice_client.clj:74-76) eli kyseessä on luonti.
                  (audit-log/log audit-logger
                                 {:new       {:attempted-operation "add-hyvaksynnan-ehto"
                                              :ehto                ehto}
                                  :id        {:hakukohdeOid   hakukohde-oid
                                              :applicationOid application-key}
                                  :session   session
                                  :operation (if (some? if-unmodified-since)
                                               audit-log/operation-modify
                                               audit-log/operation-new)})
                  (vts/add-hyvaksynnan-ehto-hakukohteessa-hakemus
                    valinta-tulos-service ehto hakukohde-oid application-key if-unmodified-since))))

        (api/DELETE "/hakukohteessa/:hakukohde-oid/hakemus/:application-key" {session :session}
          :summary "Delete hyvaksynnan-ehto hakukohteessa"
          :path-params [{hakukohde-oid :- s/Str nil}
                        {application-key :- s/Str nil}]
          :header-params [{if-unmodified-since :- s/Str nil}]
          (cond (or (nil? hakukohde-oid) (nil? application-key) (nil? if-unmodified-since))
                (response/bad-request {:error "Missing parameters"})
                (not (access-controlled-application/application-edit-authorized?
                       organization-service tarjonta-service suoritus-service session application-key))
                (response/unauthorized {:error "Unauthorized"})
                :else
                (do
                  ;; Poiston arvo menee :old-kenttään kuten muissakin poistoissa (vrt.
                  ;; application_store/auditlog-review-note), jotta operaatiosuodatus toimii.
                  ;; Poistettavaa arvoa ei haeta erikseen VTS:stä: yritys riittää, eikä
                  ;; ylimääräinen etäkutsu per poisto ole sen arvoinen.
                  (audit-log/log audit-logger
                                 {:old       {:attempted-operation "delete-hyvaksynnan-ehto"}
                                  :id        {:hakukohdeOid   hakukohde-oid
                                              :applicationOid application-key}
                                  :session   session
                                  :operation audit-log/operation-delete})
                  (vts/delete-hyvaksynnan-ehto-hakukohteessa-hakemus
                    valinta-tulos-service hakukohde-oid application-key if-unmodified-since))))

        (api/GET "/valintatapajonoissa/:hakukohde-oid/hakemus/:application-key" {session :session}
          :summary "Get hyvaksynnan-ehto valintatapajonoissa"
          :path-params [{hakukohde-oid :- s/Str nil}
                        {application-key :- s/Str nil}]
          (cond (or (nil? hakukohde-oid) (nil? application-key))
                (response/bad-request {:error "Missing parameters"})
                (not (access-controlled-application/application-view-authorized?
                       organization-service tarjonta-service suoritus-service session application-key))
                (response/unauthorized {:error "Unauthorized"})
                :else
                (vts/hyvaksynnan-ehto-valintatapajonoissa-hakemus
                  valinta-tulos-service hakukohde-oid application-key)))

        (api/GET "/muutoshistoria/hakukohteessa/:hakukohde-oid/hakemus/:application-key" {session :session}
          :summary "Get hyvaksynnan-ehto hakukohteessa muutoshistoria"
          :path-params [{hakukohde-oid :- s/Str nil}
                        {application-key :- s/Str nil}]
          (cond (or (nil? hakukohde-oid) (nil? application-key))
                (response/bad-request {:error "Missing parameters"})
                (not (access-controlled-application/application-view-authorized?
                       organization-service tarjonta-service suoritus-service session application-key))
                (response/unauthorized {:error "Unauthorized"})
                :else
                (vts/hyvaksynnan-ehto-hakukohteessa-muutoshistoria
                  valinta-tulos-service hakukohde-oid application-key)))

        (api/GET "/hakemukselle/:application-key" {session :session}
          :summary "Get hyvaksynnan-ehto hakumukselle"
          :path-params [{application-key :- s/Str nil}]
          (cond (nil? application-key)
                (response/bad-request {:error "Missing parameters"})
                (not (access-controlled-application/application-view-authorized?
                       organization-service tarjonta-service suoritus-service session application-key))
                (response/unauthorized {:error "Unauthorized"})
                :else
                (vts/hyvaksynnan-ehto-hakemukselle valinta-tulos-service application-key)))))

    (when (:dev? env)
      (api/context "/cypress" []
        :tags ["cypress-api"]

        (api/DELETE "/form" []
          :summary "Delete form and all related content"
          :body [{form-key :formKey} {:formKey s/Str}]
          (cypress/delete-form form-key)
          (response/no-content))))))

(api/defroutes resource-routes
  (api/undocumented
    (route/resources "/lomake-editori")))

(api/defroutes rich-routes
  (api/undocumented
    (api/GET "/favicon.ico" []
      (-> "public/images/rich.jpg" io/resource))))

(defn- proxy-request [service-path request]
  (let [prefix   (str "https://" (get-in config [:urls :virkailija-host]) service-path)
        path     (-> request :params :*)
        response (http/do-request {:url     (str prefix path)
                                   :method  :get
                                   :headers (dissoc (:headers request) "host")})]
    {:status  (:status response)
     :body    (:body response)
     :headers (:headers response)}))

;; All these paths are required to be proxied by raamit when running locally
;; in your dev-environment. They will get proxied to the correct test environment
;; (e.g. untuva or qa)
(api/defroutes local-raami-routes
  (api/undocumented
    (api/GET "/virkailija-raamit/*" request
      :query-params [{fingerprint :- [s/Str] nil}]
      (proxy-request "/virkailija-raamit/" request))
    (api/GET "/authentication-service/*" request
      (proxy-request "/authentication-service/" request))
    (api/GET "/cas/*" request
      (proxy-request "/cas/" request))
    (api/GET "/lokalisointi/*" request
      (proxy-request "/lokalisointi/" request))))

(defn redirect-to-service-url
  []
  (redirect (get-in config [:public-config :virkailija :service_url])))

(api/defroutes redirect-routes
  (api/undocumented
    (api/GET "/" [] (redirect-to-service-url))
    ;; NOTE: This is now needed because of the way web-server is
    ;; Set up on test and other environments. If you want
    ;; to remove this, test the setup with some local web server
    ;; with proxy_pass /lomake-editori -> <clj server>/lomake-editori
    ;; and verify that it works on test environment as well.
    (api/GET "/lomake-editori" [] (redirect-to-service-url))))

(api/defroutes dashboard-routes
  (api/undocumented
    (api/GET "/dashboard" []
      (selmer/render-file "templates/dashboard.html" {}))))

(defn status-routes
  [system]
  (api/context "/status" []
    :tags ["status-api"]
    (api/GET "/caches" []
      :return s/Any
      (response/ok
        (reduce (fn [m [_ component]]
                  (if (satisfies? cache/Stats component)
                    (assoc m (:name component) (cache/stats component))
                    m))
                {}
                system)))))

(defrecord Handler []
  component/Lifecycle

  (start [this]
    (assoc this :routes (-> (api/api
                              {:swagger    {:spec "/lomake-editori/swagger.json"
                                            :ui   "/lomake-editori/api-docs"
                                            :data {:info {:version     "1.0.0"
                                                          :title       "Ataru Clerk API"
                                                          :description "Specifies the clerk API for Ataru"}
                                                   :tags [{:name "form-api" :description "Form handling"}
                                                          {:name "applications-api" :description "Application handling"}
                                                          {:name "koodisto-api" :description "Koodisto service"}
                                                          {:name "files-api" :description "File service"}]}}
                               :exceptions {:handlers {::ex/request-parsing
                                                       (ex/with-logging ex/request-parsing-handler :warn)
                                                       ::ex/request-validation
                                                       (ex/with-logging ex/request-validation-handler :warn)
                                                       ::ex/response-validation
                                                       (ex/with-logging ex/response-validation-handler :error)
                                                       ::ex/default
                                                       (ex/with-logging ex/safe-handler :error)}}}

                              redirect-routes
                              (when (:dev? env) rich-routes)
                              (when (:dev? env) local-raami-routes)
                              resource-routes
                              (api/context "/lomake-editori" []
                                test-routes
                                dashboard-routes
                                (status-routes this)
                                (api/middleware [user-feedback/wrap-user-feedback
                                                 (create-wrap-database-backed-session (:session-store this))
                                                 access-logging/wrap-session-access-logging
                                                 #(crdsa-auth-middleware/with-authentication % (auth-utils/cas-auth-url))]
                                                (api/middleware [session-client/wrap-session-client-headers
                                                                 session-timeout/wrap-idle-session-timeout]
                                                                (handoff-routes this)
                                                                app-routes
                                                  (api-routes this))
                                  (auth-routes (select-keys this [:login-cas-client
                                                                  :person-service
                                                                  :organization-service
                                                                  :audit-logger
                                                                  :session-store]))))
                              (api/undocumented
                                (route/not-found "Not found")))
                            (wrap-defaults (-> site-defaults
                                               (assoc :session nil)
                                               (update :responses dissoc :content-types)
                                               (update :security dissoc :content-type-options :anti-forgery)))
                            (access-logging/wrap-access-logging)
                            (timbre-access-logging/wrap-timbre-access-logging
                             {:path (str (-> config :log :virkailija-base-path)
                                         "/access_ataru-editori"
                                         (when (:hostname env) (str "_" (:hostname env))))})
                            (wrap-gzip)
                            (cache-control/wrap-cache-control))))

  (stop [this]
    (when
      (contains? this :routes)
      (assoc this :routes nil))))

(defn new-handler []
  (->Handler))
