(ns photochem.photos.store
  "Content-addressed photo storage on a local/shared volume + image helpers."
  (:require [clojure.java.io :as io])
  (:import (java.awt RenderingHints)
           (java.awt.image BufferedImage)
           (java.io ByteArrayInputStream ByteArrayOutputStream File)
           (javax.imageio ImageIO)))

(set! *warn-on-reflection* true)

(defn rel-path [^String sha] (str (subs sha 0 2) "/" sha ".jpg"))

(defn file-for ^File [dir rel] (io/file dir rel))

(defn save! [dir ^String sha ^bytes bs]
  (let [rel (rel-path sha)
        f (file-for dir rel)]
    (when-not (.exists f)
      (io/make-parents f)
      (let [tmp (File. (str (.getPath f) ".tmp"))]
        (io/copy bs tmp)
        (.renameTo tmp f)))
    rel))

(defn read-image ^BufferedImage [^bytes bs]
  (or (ImageIO/read (ByteArrayInputStream. bs))
      (throw (ex-info "Not a decodable image" {:bytes (alength bs)}))))

(defn- scaled-gray
  "w x h grayscale copy of img."
  ^BufferedImage [^BufferedImage img w h]
  (let [out (BufferedImage. w h BufferedImage/TYPE_BYTE_GRAY)
        g (.createGraphics out)]
    (.setRenderingHint g RenderingHints/KEY_INTERPOLATION RenderingHints/VALUE_INTERPOLATION_BILINEAR)
    (.drawImage g img 0 0 w h nil)
    (.dispose g)
    out))

(defn phash-hex
  "64-bit difference hash (dHash) as 16 hex chars: robust to resizing/re-encoding,
   which is what cross-source duplicate photos look like."
  [^BufferedImage img]
  (let [small (scaled-gray img 9 8)
        raster (.getRaster small)
        bits (for [y (range 8) x (range 8)]
               (< (.getSample raster (int x) (int y) 0) (.getSample raster (int (inc x)) (int y) 0)))
        n (reduce (fn [^BigInteger acc b] (cond-> (.shiftLeft acc 1) b (.setBit 0))) BigInteger/ZERO bits)]
    (format "%016x" n)))

(defn hamming [^String a ^String b]
  (.bitCount (.xor (BigInteger. a 16) (BigInteger. b 16))))

(defn resize-jpeg
  "Scales the image so its width is at most max-w; returns JPEG bytes."
  ^bytes [^bytes bs max-w]
  (let [img (read-image bs)
        w (.getWidth img) h (.getHeight img)
        scale (min 1.0 (/ (double max-w) w))
        nw (max 1 (int (* w scale))) nh (max 1 (int (* h scale)))
        out (BufferedImage. nw nh BufferedImage/TYPE_INT_RGB)
        g (.createGraphics out)]
    (.setRenderingHint g RenderingHints/KEY_INTERPOLATION RenderingHints/VALUE_INTERPOLATION_BILINEAR)
    (.drawImage g img 0 0 nw nh nil)
    (.dispose g)
    (let [baos (ByteArrayOutputStream.)]
      (ImageIO/write out "jpg" baos)
      (.toByteArray baos))))
