(ns ataru.hakija.core
  (:require [reagent.dom.client :as reagent-dom-client]
            [reagent.core :as r]
            [re-frame.core :as re-frame]
            [re-frame.db :refer [app-db]]
            [ataru.cljs-util :as cljs-util]
            [ataru.hakija.hakija-ajax :as ajax]
            [ataru.hakija.application-view :refer [form-view]]
            [ataru.hakija.application-handlers]             ;; required although no explicit dependency
            [ataru.hakija.application-hakukohde-handlers]   ;; required although no explicit dependency
            [ataru.hakija.application-tutkinto-handlers]   ;; required although no explicit dependency
            [ataru.hakija.subs]                             ;; required although no explicit dependency
            [ataru.application-common.fx]                   ; ataru.application-common.fx must be required to have common fx handlers enabled
            [ataru.application-common.cofx]
            [ataru.hakija.component-handlers.dropdown-component-handlers]
            [ataru.util :as u]
            [cemerick.url :as url]
            [goog.string :as gstring]
            [clojure.string :as string]
            [ataru.schema-validation :as schema-validation]))

(enable-console-print!)

(defonce root (atom nil))

(defn- path-match
  [path re]
  (when-let [re-match (re-matches re path)]
    (nth re-match 1)))

(def ^:private oppija-application-path #"/hakemus/auth/application/([^/]+)/?")

(def ^:private virkailija-application-path #"/hakemus/virkailija/application/([^/]+)/?")

(defn- application-key-from-url
  "Hakemuksen tunniste virheraporttiin: salaisuudella avatessa osoitteen application-key-parametrista,
   istunnolla avatessa polusta."
  []
  (or (-> (.. js/window -location -href)
          (url/url)
          (get-in [:query "application-key"]))
      (let [path (cljs-util/get-path)]
        (or (path-match path oppija-application-path)
            (path-match path virkailija-application-path)))))

(defn- dispatch-form-load
  []
  (let [path              (cljs-util/get-path)
        oppija-application-key (path-match path oppija-application-path)
        virkailija-application-key (path-match path virkailija-application-path)
        virkailija-haku-oid    (path-match path #"/hakemus/virkailija/haku/([^/]+)/?")
        virkailija-form-key    (path-match path #"/hakemus/virkailija/form/([^/]+)/?")
        hakukohde-oid     (path-match path #"/hakemus/hakukohde/(.+)/?")
        haku-oid          (path-match path #"/hakemus/haku/(.+)/?")
        form-key          (path-match path #"/hakemus/(.+)/?")
        query-params      (cljs-util/extract-query-params)
        hakija-secret     (:modify query-params)
        virkailija-secret (:virkailija-secret query-params)
        hakukohteet       (string/split (:hakukohteet query-params) #",")
        demo              (:demo query-params)
        demo-lang         (:lang query-params)]
    (cljs-util/unset-query-param "modify")
    (cljs-util/unset-query-param "virkailija-secret")
    (when (and (u/not-blank? demo) (= "true" demo))
      (re-frame/dispatch [:application/set-demo-requested demo-lang]))
    (cond
      ; Hakemuksen avaus oppijan sessiolla; tarkistettava ennen lomakeavainta, joka vastaisi myös tätä polkua.
      (u/not-blank? oppija-application-key)
      (re-frame/dispatch [:application/get-application-by-oppija-session oppija-application-key])

      ; Virkailijan istunnolla avattavat sivut; tarkistettava ennen hakua ja lomakeavainta.
      (u/not-blank? virkailija-application-key)
      (re-frame/dispatch [:application/get-application-by-virkailija-session
                          virkailija-application-key
                          (= "true" (:rewrite query-params))])

      (u/not-blank? virkailija-haku-oid)
      (re-frame/dispatch [:application/get-latest-form-by-haku virkailija-haku-oid hakukohteet {:virkailija-session {:haku-oid virkailija-haku-oid}}])

      (u/not-blank? virkailija-form-key)
      (re-frame/dispatch [:application/get-latest-form-by-key virkailija-form-key {:virkailija-session {:form-key virkailija-form-key}}])

      (u/not-blank? hakukohde-oid)
      (re-frame/dispatch [:application/get-latest-form-by-hakukohde hakukohde-oid virkailija-secret])

      (u/not-blank? haku-oid)
      (re-frame/dispatch [:application/get-latest-form-by-haku haku-oid hakukohteet virkailija-secret])

      (u/not-blank? form-key)
      (re-frame/dispatch [:application/get-latest-form-by-key form-key virkailija-secret])

      (u/not-blank? hakija-secret)
      (re-frame/dispatch [:application/get-application-by-hakija-secret hakija-secret])

      (u/not-blank? virkailija-secret)
      (re-frame/dispatch [:application/get-application-by-virkailija-secret virkailija-secret]))))

(defn mount-root []
  (schema-validation/enable-schema-fn-validation)
  (re-frame/clear-subscription-cache!)
  (let [container (.getElementById js/document "app")]
    (when-not @root
      (reset! root (reagent-dom-client/create-root container)))
    (reagent-dom-client/render @root [form-view])))

(defn network-listener []
  (.addEventListener js/window "online" (fn [] (re-frame/dispatch [:application/network-online])))
  (.addEventListener js/window "offline" (fn [] (re-frame/dispatch [:application/network-offline]))))

(re-frame/reg-event-db
  :application/handle-client-error
  (fn [db _] db))

(defn ^:export init []
  (cljs-util/set-global-error-handler! #(ajax/http {:method    :post
                                                    :post-data %
                                                    :url       "/hakemus/api/client-error"
                                                    :handler   [:application/handle-client-error]})
                                       #(let [form (:form @app-db)]
                                          (gstring/format "Hakija form=%s, id=%s, haku-oid=%s, lang=%s, application-key=%s"
                                                          (:key form)
                                                          (:id form)
                                                          (get-in form [:tarjonta :haku-oid])
                                                          (:selected-language form)
                                                          (application-key-from-url))))
  (network-listener)
  (mount-root)
  ; Sivun kieli-attribuutti seuraa näytettävää kieltä, jotta ruudunlukija lukee sisällön oikealla kielellä.
  ; Palvelin asettaa sen osoitteen lang-parametrista, mutta esimerkiksi muokattava hakemus näytetään
  ; lähetyskielellään ja hakija voi vaihtaa lomakkeen kieltä.
  (r/track! (fn []
              (when-let [lang @(re-frame/subscribe [:application/selected-language])]
                (set! (.. js/document -documentElement -lang) (name lang)))))
  (re-frame/dispatch-sync [:application/initialize-db])
  (dispatch-form-load))
