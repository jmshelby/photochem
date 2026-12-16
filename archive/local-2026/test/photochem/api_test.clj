(ns ^:integration photochem.api-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [io.pedestal.connector.test :as pt]
            [photochem.api.server :as server]
            [photochem.db :as db]
            [photochem.photos.store :as store]
            [photochem.test-util :as tu]
            [photochem.util :as u])
  (:import (java.awt.image BufferedImage)
           (java.io ByteArrayOutputStream)
           (javax.imageio ImageIO)))

(use-fixtures :once (tu/with-test-system #{:mongo :queue}))

(def cats ["kitchen" "bedroom:primary" "bathroom:primary" "living_room"])

(defn seed! []
  (let [m (tu/mongo)
        dir (get-in (tu/cfg) [:photos :dir])
        b (ByteArrayOutputStream.)
        _ (ImageIO/write (BufferedImage. 8 8 BufferedImage/TYPE_INT_RGB) "jpg" b)
        rel (store/save! dir "ab0000" (.toByteArray b))]
    (doseq [i (range 8)
            :let [pid (str "house" i)]]
      (db/insert-one! m :properties {:_id pid :status "active" :price (+ 400000 (* i 10000)) :beds 3 :baths 2
                                     :sqft 2000 :address {:line (str i " Secret St") :city "Parker"}
                                     :sources [{:source "realtor" :url (str "https://example.com/" i)}]
                                     :location {:type "Point" :coordinates [(+ -104.76 (* i 0.001)) 39.52]}
                                     :comparable_categories cats})
      (db/insert-one! m :photos {:_id (str pid "-ext") :property_id pid :status "classified" :path rel :position 0
                                 :classification {:category "exterior_front" :comparable false}})
      (doseq [[j k] (map-indexed vector cats)]
        (db/insert-one! m :photos {:_id (str pid "-" j) :property_id pid :status "classified" :path rel
                                   :position (inc j)
                                   :classification {:category (first (str/split k #":")) :compare_key k
                                                    :comparable true}})))))

(defn req [conn method url & {:keys [body token]}]
  (let [r (pt/response-for conn method url
                           :headers (cond-> {"content-type" "application/json"}
                                      token (assoc "x-visitor-id" token))
                           :body (some-> body u/->json))]
    (assoc r :json (when (some-> (get-in r [:headers "Content-Type"]) (str/includes? "json"))
                     (u/<-json (:body r))))))

(deftest discovery-flow
  (seed!)
  (let [conn (server/create-connector tu/*sys*)
        first-visit (req conn :get "/api/sessions")
        token-a (get-in first-visit [:headers "X-Visitor-Token"])
        token-b (get-in (req conn :get "/api/sessions") [:headers "X-Visitor-Token"])]
    (testing "new visitors get a signed HttpOnly cookie and a token"
      (is (str/includes? (get-in first-visit [:headers "Set-Cookie"]) "HttpOnly"))
      (is (not= token-a token-b)))
    (testing "pool preview"
      (is (= 8 (get-in (req conn :get "/api/pool/preview?area=parker" :token token-a) [:json :count]))))
    (let [created (req conn :post "/api/sessions" :token token-a :body {:area "parker" :price_max 500000})
          sid (get-in created [:json :session_id])]
      (is (= 201 (:status created)))
      (is (= 8 (get-in created [:json :pool_size])))
      (testing "refresh-safe: next returns the same pending comparison"
        (let [n1 (req conn :get (str "/api/sessions/" sid "/next") :token token-a)
              n2 (req conn :get (str "/api/sessions/" sid "/next") :token token-a)]
          (is (= (get-in n1 [:json :comparison_id]) (get-in n2 [:json :comparison_id])))
          (testing "no identities leak before results"
            (is (not (re-find #"house\d|Secret|example\.com" (:body n1)))))
          (testing "opaque image urls serve jpegs"
            (let [img (pt/response-for conn :get (get-in n1 [:json :left :img]))]
              (is (= 200 (:status img)))
              (is (= "image/jpeg" (get-in img [:headers "Content-Type"])))))
          (let [cid (get-in n1 [:json :comparison_id])
                url (str "/api/sessions/" sid "/comparisons/" cid)
                a1 (req conn :post url :token token-a :body {:choice "left"})
                a2 (req conn :post url :token token-a :body {:choice "right"})]
            (is (= 1 (get-in a1 [:json :comparisons])))
            (is (true? (get-in a2 [:json :duplicate])) "double tap is idempotent")
            (is (= 400 (:status (req conn :post url :token token-a :body {:choice "maybe"})))))))
      (testing "other visitors cannot see the session"
        (is (= 404 (:status (req conn :get (str "/api/sessions/" sid "/next") :token token-b))))
        (is (empty? (get-in (req conn :get "/api/sessions" :token token-b) [:json :sessions]))))
      (testing "answer until done"
        (loop [i 0]
          (let [n (:json (req conn :get (str "/api/sessions/" sid "/next") :token token-a))]
            (when (and (not (:done n)) (< i 200))
              (is (not= (:left n) (:right n)))
              (req conn :post (str "/api/sessions/" sid "/comparisons/" (:comparison_id n))
                   :token token-a :body {:choice (if (even? i) "left" "right")})
              (recur (inc i))))))
      (testing "finish + results reveal identities"
        (let [r (req conn :post (str "/api/sessions/" sid "/finish") :token token-a)
              matches (get-in r [:json :matches])]
          (is (= "finished" (get-in r [:json :status])))
          (is (pos? (count matches)))
          (is (= 1 (:rank (first matches))))
          (is (re-find #"Secret St" (get-in (first matches) [:address :line])))
          (is (str/ends-with? (:photo (first matches)) "-ext/file") "exterior photo revealed")))
      (testing "session list shows finished badge data"
        (let [s (first (get-in (req conn :get "/api/sessions" :token token-a) [:json :sessions]))]
          (is (= "finished" (:status s)))
          (is (= 3 (count (:top_matches_preview s))))))
      (testing "too-small pool is rejected"
        (is (= 422 (:status (req conn :post "/api/sessions" :token token-a :body {:area "golden"}))))))))

(deftest same-origin-requests-pass-cors-from-any-hostname
  (let [conn (server/create-connector tu/*sys*)
        call (fn [origin host]
               (:status (pt/response-for conn :post "/api/sessions"
                                         :headers {"content-type" "application/json"
                                                   "origin" origin "host" host}
                                         :body (u/->json {:area "parker"}))))]
    (is (not= 403 (call "https://abc.trycloudflare.com" "abc.trycloudflare.com"))
        "app served via a tunnel/domain calls its own API")
    (is (= 403 (call "https://evil.example" "abc.trycloudflare.com"))
        "other origins are still rejected")))
