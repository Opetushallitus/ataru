(ns ataru.util.random
  (:refer-clojure :exclude [bytes])
  (:require [clojure.string :as string])
  (:import java.security.SecureRandom
           [java.security MessageDigest]
           [java.nio.charset StandardCharsets]
           [org.apache.commons.codec.binary Base64]))

(defn- bytes
  [size]
  (let [seed (byte-array size)]
    (.nextBytes (SecureRandom.) seed)
    seed))

(defn- base64
  [size]
  (String. (Base64/encodeBase64 (bytes size))))

(defn url-part
  [size]
  (-> (base64 size)
      (string/replace "+" "-")
      (string/replace "/" "_")
      (string/replace "=" "")))

(defn sha256-hex
  "Merkkijonon SHA-256-tiiviste heksadesimaaleina, esim. satunnaisen istuntoavaimen tallentamiseen
   tietokantaan. Satunnaiselle 256-bittiselle arvolle suolaa tai hidasta tiivistettä ei tarvita."
  [value]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256")
                        (.getBytes ^String value StandardCharsets/UTF_8))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) digest))))
