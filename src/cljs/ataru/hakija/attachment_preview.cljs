(ns ataru.hakija.attachment-preview
  "Hakijan lisäämän liitteen esikatselu ennen hakemuksen lähettämistä. Liite näytetään
   suoraan selaimen muistista: tiedostoa ei haeta palvelimelta eikä esikatselulle ole
   palvelinrajapintaa."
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

(re-frame/reg-fx
  :create-attachment-object-urls
  (fn [attachments]
    (doseq [{:keys [file on-created]} attachments]
      (let [created (fn [content-type]
                      (re-frame/dispatch
                        (conj on-created
                              (create-object-url file content-type)
                              (some? content-type))))]
        (-> (read-header file)
            (.then (fn [buffer] (preview-content-type (js/Uint8Array. buffer)))
                   (constantly nil))
            (.then created))))))

(re-frame/reg-fx
  :revoke-all-attachment-object-urls
  ; Vapauttaa kaikki esikatselua varten luodut osoitteet, myös ne, joiden liite on
  ; poistunut hakemukselta muuta reittiä (esim. hakukohteen poiston mukana).
  (fn [_]
    (let [[object-urls _] (reset-vals! created-object-urls #{})]
      (doseq [object-url object-urls]
        (js/URL.revokeObjectURL object-url)))))
