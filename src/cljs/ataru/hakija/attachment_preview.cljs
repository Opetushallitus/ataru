(ns ataru.hakija.attachment-preview
  "Liitteen esikatselu ja lataus selaimen muistista (blob-osoite). Hakijan juuri lisäämä
   liite luetaan suoraan valitusta tiedostosta. Vahvasti tunnistautuneen hakijan aiemmin
   tallentama liite haetaan lyhytaikaisella allekirjoitetulla osoitteella suoraan
   tallennuspalvelusta, jolloin osoite ei näy osoiterivillä eikä jää selainhistoriaan."
  (:require [re-frame.core :as re-frame]))

(def ^:private header-length 12)

(defn- starts-with-bytes? [bs offset expected]
  (and (<= (+ offset (count expected)) (.-length bs))
       (every? true? (map-indexed (fn [i b] (= b (aget bs (+ offset i)))) expected))))

(defn- ascii [s]
  (map #(.charCodeAt s %) (range (count s))))

(defn preview-content-type
  "Tunnistaa tiedoston tyypin sen alkutavuista. Palauttaa MIME-tyypin, jos selain
   osaa näyttää tiedoston sellaisenaan (PDF tai kuva), muuten nil. Tyyppi päätellään
   sisällöstä eikä tiedostopäätteestä, jotta harhaanjohtavasti nimettyä tiedostoa ei
   avata esimerkiksi HTML-sivuna."
  [bs]
  (cond
    (starts-with-bytes? bs 0 (ascii "%PDF-"))
    "application/pdf"

    (starts-with-bytes? bs 0 [0x89 0x50 0x4E 0x47 0x0D 0x0A 0x1A 0x0A])
    "image/png"

    (starts-with-bytes? bs 0 [0xFF 0xD8 0xFF])
    "image/jpeg"

    (or (starts-with-bytes? bs 0 (ascii "GIF87a"))
        (starts-with-bytes? bs 0 (ascii "GIF89a")))
    "image/gif"

    (and (starts-with-bytes? bs 0 (ascii "RIFF"))
         (starts-with-bytes? bs 8 (ascii "WEBP")))
    "image/webp"

    :else
    nil))

(def ^:private previewable-content-types
  #{"application/pdf" "image/png" "image/jpeg" "image/gif" "image/webp"})

(defn previewable-content-type?
  "Voiko tallennetun liitteen todennäköisesti esikatsella. Arvio perustuu Liiterin
   tunnistamaan tyyppiin, ja lopullinen päätös tehdään haetun tiedoston alkutavuista."
  [content-type]
  (contains? previewable-content-types content-type))

(defonce ^:private created-object-urls (atom #{}))

(defn- create-object-url [file content-type]
  ; Tunnistamaton tiedosto saa yleisen tyypin, jolloin selain ei yritä näyttää sitä
  ; vaan ainoastaan tallentaa sen.
  (let [object-url (js/URL.createObjectURL
                     (js/Blob. #js [file] #js {:type (or content-type "application/octet-stream")}))]
    (swap! created-object-urls conj object-url)
    object-url))

(defn- read-header [file]
  ; Synkroninen virhe (esim. vanha selain ilman Blob.arrayBufferia) ei saa estää
  ; liitteen latausta palvelimelle, joten se muutetaan hylätyksi lupaukseksi.
  (try
    (.arrayBuffer (.slice file 0 header-length))
    (catch :default e
      (js/Promise.reject e))))

(defn- create-object-url-with-detected-type
  "Tunnistaa tiedoston tyypin ja luo sille osoitteen. Kutsuu on-created-funktiota
   osoitteella ja tiedolla, voiko tiedoston esikatsella."
  [file on-created]
  (-> (read-header file)
      (.then (fn [buffer] (preview-content-type (js/Uint8Array. buffer)))
             (constantly nil))
      (.then (fn [content-type]
               (on-created (create-object-url file content-type) (some? content-type))))))

(re-frame/reg-fx
  :create-attachment-object-urls
  (fn [attachments]
    (doseq [{:keys [file on-created]} attachments]
      (create-object-url-with-detected-type
        file
        (fn [object-url previewable?]
          (re-frame/dispatch (conj on-created object-url previewable?)))))))

(defn- release-saved-attachments-on-pagehide []
  (re-frame/dispatch-sync [:application/release-saved-attachment-object-urls]))

(def ^:private saved-attachment-fetch-timeout-ms
  ; Riittää isonkin liitteen hakuun hitaalla yhteydellä, mutta jumiutunut haku ei jätä
  ; painikkeita pois käytöstä ja tyhjää esikatseluvälilehteä auki.
  120000)

(re-frame/reg-fx
  :fetch-saved-attachment-object-url
  ; Haetun tiedoston kopio vapautetaan, kun hakija poistuu sivulta. Selain vapauttaisi sen
  ; muutenkin, mutta takaisin palattaessa selaimen välimuistista palautettu sivu pitäisi
  ; kopion elossa. Sama funktio lisätään kuuntelijaksi vain kerran. Haku keskeytetään, jos se
  ; ei valmistu aikarajassa, ja käsitellään kuten epäonnistunut haku.
  (fn [{:keys [url on-created on-failure]}]
    (.addEventListener js/window "pagehide" release-saved-attachments-on-pagehide)
    (let [controller (js/AbortController.)
          timeout    (js/setTimeout #(.abort controller) saved-attachment-fetch-timeout-ms)]
      (-> (js/fetch url #js {:credentials "omit" :cache "no-store" :signal (.-signal controller)})
          (.then (fn [response]
                   (if (.-ok response)
                     (.blob response)
                     (throw (js/Error. (str "Attachment fetch failed with status " (.-status response)))))))
          (.then (fn [blob]
                   (js/clearTimeout timeout)
                   (create-object-url-with-detected-type
                     blob
                     (fn [object-url previewable?]
                       (re-frame/dispatch (conj on-created object-url previewable?))))))
          (.catch (fn [_]
                    (js/clearTimeout timeout)
                    (re-frame/dispatch on-failure)))))))

(defn- start-download [object-url filename]
  (let [link (.createElement js/document "a")]
    (set! (.-href link) object-url)
    (set! (.-download link) filename)
    (.appendChild (.-body js/document) link)
    (.click link)
    (.removeChild (.-body js/document) link)))

(re-frame/reg-fx
  :open-attachment-object-url
  ; Esikatselu avataan välilehteen, jonka hakija avasi painiketta painaessaan. Selaimet
  ; estävät uuden välilehden avaamisen vasta tiedoston haun valmistuttua, koska painallus
  ; on silloin jo ohi. Jos selain esti välilehden tai tiedostoa ei voi esikatsella,
  ; tiedosto ladataan koneelle. Jos hakija sulki välilehden ennen haun valmistumista,
  ; mitään ei tehdä.
  (fn [{:keys [object-url previewable? mode preview-window filename on-downloaded]}]
    (let [download! (fn []
                      (start-download object-url filename)
                      (when on-downloaded
                        (js/setTimeout on-downloaded 0)))]
      (cond
        (= :download mode)
        (download!)

        (nil? preview-window)
        (download!)

        (.-closed preview-window)
        nil

        previewable?
        (do (set! (.-opener preview-window) nil)
            (.replace (.-location preview-window) object-url))

        :else
        (do (.close preview-window)
            (download!))))))

(re-frame/reg-fx
  :close-attachment-preview-window
  (fn [preview-window]
    (some-> preview-window .close)))

(re-frame/reg-fx
  :revoke-all-attachment-object-urls
  ; Vapauttaa kaikki esikatselua varten luodut osoitteet, myös ne, joiden liite on
  ; poistunut hakemukselta muuta reittiä (esim. hakukohteen poiston mukana).
  (fn [_]
    (let [[object-urls _] (reset-vals! created-object-urls #{})]
      (doseq [object-url object-urls]
        (js/URL.revokeObjectURL object-url)))))
