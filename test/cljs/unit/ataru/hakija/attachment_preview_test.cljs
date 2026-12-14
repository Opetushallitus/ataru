(ns ataru.hakija.attachment-preview-test
  (:require [cljs.test :refer-macros [deftest is]]
            [ataru.hakija.attachment-preview :as attachment-preview]))

(defn- content-type [bs]
  (attachment-preview/preview-content-type (js/Uint8Array. (clj->js bs))))

(defn- ascii [s]
  (map #(.charCodeAt s %) (range (count s))))

(deftest recognizes-pdf-and-images-from-leading-bytes
  (is (= "application/pdf" (content-type (ascii "%PDF-1.4\n"))))
  (is (= "image/png" (content-type [0x89 0x50 0x4E 0x47 0x0D 0x0A 0x1A 0x0A 0 0])))
  (is (= "image/jpeg" (content-type [0xFF 0xD8 0xFF 0xE0])))
  (is (= "image/gif" (content-type (ascii "GIF89a..."))))
  (is (= "image/gif" (content-type (ascii "GIF87a..."))))
  (is (= "image/webp" (content-type (ascii "RIFF\u0000\u0000\u0000\u0000WEBP")))))

(deftest does-not-trust-anything-else
  (is (nil? (content-type (ascii "<html><body>"))))
  (is (nil? (content-type (ascii "PK\u0003\u0004"))))
  (is (nil? (content-type (ascii "RIFF\u0000\u0000\u0000\u0000WAVE"))))
  (is (nil? (content-type (ascii "%PD"))))
  (is (nil? (content-type []))))

(deftest estimates-previewability-of-saved-attachment-from-its-content-type
  (is (attachment-preview/previewable-content-type? "application/pdf"))
  (is (attachment-preview/previewable-content-type? "image/jpeg"))
  (is (not (attachment-preview/previewable-content-type? "image/svg+xml")))
  (is (not (attachment-preview/previewable-content-type? "text/html")))
  (is (not (attachment-preview/previewable-content-type? nil))))
