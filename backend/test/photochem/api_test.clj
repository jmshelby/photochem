(ns ^:integration photochem.api-test
  "The whole app through its API, as Lambda gets it, on the local AWS emulator. Photos come
   from a stub, never the network."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [photochem.api.photos :as photos]
            [photochem.api.routes :as routes]
            [photochem.api.visitor :as visitor]
            [photochem.aws.handlers.api :as lambda]
            [photochem.store :as store]
            [photochem.test-util :as tu]
            [photochem.util :as u])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream)
           (java.util Base64)))

(use-fixtures :once tu/with-store)
(use-fixtures :each tu/empty-table)

(def tags ["kitchen" "living_room" "dining_room" "closet"])

(defn- seed! []
  (doseq [i (range 8)
          :let [id (str "house" i)
                photo (fn [n tag] {:url (str "https://ap.rdcpix.com/" id "-" tag "s.jpg") :position n :source-labels [tag]})]]
    (store/upsert-listing! (tu/store)
                           {:source "realtor" :source-id id :url (str "https://example.com/" i) :status "active"
                            :price (+ 400000 (* i 10000)) :beds 3 :baths 2 :sqft 2000
                            :address {:line (str i " Secret St") :city "Parker" :state "CO" :zip "80134"}
                            :location [(+ -104.76 (* i 0.001)) 39.52]
                            :photos (into (vec (map-indexed photo tags)) [(photo 4 "bedroom") (photo 5 "house_view")])})))

(def fetched (atom []))

(defn- app []
  (reset! fetched [])
  (routes/handler (assoc tu/*sys* :client :none)))

(defn- call
  "One request through the Lambda's own event format."
  [app method path & {:keys [body token cookie query]}]
  (with-redefs [photos/fetch (fn [_ photo] (swap! fetched conj (:source_url photo))
                               {:status 200 :type "image/jpeg" :bytes (byte-array [1 -2 3])})]
    (let [event {:version "2.0" :rawPath path :queryStringParameters query
                 :headers (cond-> {:content-type "application/json"} token (assoc :x-visitor-id token))
                 :cookies (when cookie [cookie "other=1"])
                 :body (some-> body u/->json) :isBase64Encoded false
                 :requestContext {:http {:method (str/upper-case (name method))}}}
          out (ByteArrayOutputStream.)
          _ (lambda/handle app (ByteArrayInputStream. (.getBytes (u/->json event) "UTF-8")) out)
          r (u/<-json (str out))]
      (cond-> r
        (some-> (get-in r [:headers :Content-Type]) (str/includes? "json")) (assoc :json (u/<-json (:body r)))))))

(deftest discovery-flow
  (seed!)
  (let [app (app)
        call (partial call app)
        first-visit (call :get "/api/sessions")
        token-a (get-in first-visit [:headers :X-Visitor-Token])
        token-b (get-in (call :get "/api/sessions") [:headers :X-Visitor-Token])]
    (testing "new visitors get a signed HttpOnly cookie and a token"
      (is (re-find #"^pc_vid=.*Secure; HttpOnly; SameSite=Lax" (first (:cookies first-visit))))
      (is (not= token-a token-b)))
    (testing "pool preview, by area or by circle"
      (is (= {:count 8 :min_pool 4 :categories {:closet 8 :dining_room 8 :kitchen 8 :living_room 8}}
             (:json (call :get "/api/pool/preview" :query {:area "parker"}))))
      (is (= 3 (get-in (call :get "/api/pool/preview" :query {:lng "-104.76" :lat "39.52" :radius_km "5" :price_max "420000"})
                       [:json :count])))
      (is (= 400 (:statusCode (call :get "/api/pool/preview"))))
      (is (= 400 (:statusCode (call :get "/api/pool/preview" :query {:lng "x" :lat "39" :radius_km "5"})))))
    (let [created (call :post "/api/sessions" :token token-a :body {:area "parker" :price_max 500000})
          sid (get-in created [:json :session_id])
          at (fn [& more] (apply str "/api/sessions/" sid more))
          bodies (atom [])
          previous (atom nil)
          next! (fn [] (let [r (call :get (at "/next") :token token-a)] (swap! bodies conj (:body r)) (:json r)))]
      (is (= 201 (:statusCode created)))
      (is (= 8 (get-in created [:json :pool_size])))
      (is (= "Parker · up to $500k" (get-in created [:json :label])))
      (testing "a refresh shows the same comparison"
        (let [n (next!)]
          (is (= n (next!)))
          (testing "whose images are opaque and cacheable"
            (let [img (call :get (get-in n [:left :img]))]
              (is (= 200 (:statusCode img)))
              (is (= [1 -2 3] (vec (.decode (Base64/getDecoder) ^String (:body img)))))
              (is (:isBase64Encoded img))
              (is (= {:Content-Type "image/jpeg" :Cache-Control "public, max-age=31536000, immutable"} (:headers img)))
              (is (nil? (:cookies img)))
              (is (str/includes? (first @fetched) (str/replace (:category_label n) #" " "_")) "and of the room it says"))
            (is (= 404 (:statusCode (call :get (str/replace (get-in n [:left :img]) "left" "top")))))
            (is (= "no-store" (get-in (call :get "/img/nope/left") [:headers :Cache-Control])) "a miss isn't cached"))
          (let [url (at "/comparisons/" (:comparison_id n))
                a1 (call :post url :token token-a :body {:choice "left"})
                a2 (call :post url :token token-a :body {:choice "right"})]
            (is (:upcoming n))
            (is (= 200 (:statusCode (call :get (get-in n [:upcoming :left :img])))) "its photos can load early")
            (is (= 1 (get-in a1 [:json :comparisons])))
            (is (true? (get-in a2 [:json :duplicate])) "a double tap changes nothing")
            (is (= 400 (:statusCode (call :post url :token token-a :body {:choice "maybe"}))))
            (is (= 404 (:statusCode (call :post (at "/comparisons/nope") :token token-a :body {:choice "left"})))))))
      (testing "other visitors can't see the session"
        (is (= 404 (:statusCode (call :get (at "/next") :token token-b))))
        (is (= 404 (:statusCode (call :get (at "/results") :token token-b))))
        (is (= 404 (:statusCode (call :delete (at) :token token-b))))
        (is (empty? (get-in (call :get "/api/sessions" :token token-b) [:json :sessions]))))
      (testing "answer until done"
        (loop [i 0]
          (let [n (next!)]
            (when (and (not (:done n)) (< i 200))
              (is (not= (:left n) (:right n)))
              (when-let [u (:upcoming @previous)]
                (is (= (:comparison_id u) (:comparison_id n)) "what was announced comes next"))
              (reset! previous n)
              (call :post (at "/comparisons/" (:comparison_id n))
                    :token token-a :body {:choice (if (even? i) "left" "right")})
              (recur (inc i)))))
        (is (< 20 (count @bodies) 200)))
      (testing "nothing told which homes they were"
        (let [ids (map :id (store/homes-for-sale (tu/store) [-104.76 39.52] 5000))
              all (str/join @bodies)]
          (is (= 8 (count ids)))
          (is (not (re-find #"house|Secret|example\.com|rdcpix" all)))
          (is (not-any? #(str/includes? all %) ids))))
      (testing "finishing reveals them"
        (let [r (:json (call :post (at "/finish") :token token-a))
              top (first (:matches r))]
          (is (= "finished" (:status r)))
          (is (= 8 (count (:matches r))))
          (is (= [1 100] ((juxt :rank :score) top)))
          (is (re-find #"Secret St" (get-in top [:address :line])))
          (is (str/starts-with? (:url top) "https://example.com/"))
          (call :get (:photo top))
          (is (str/ends-with? (last @fetched) "house_views.jpg") "with the front of the home")
          (is (= r (:json (call :get (at "/results") :token token-a))) "and stays that way")
          (is (= {:done true :progress 1.0} (next!)))
          (let [s (first (get-in (call :get "/api/sessions" :token token-a) [:json :sessions]))]
            (is (= "finished" (:status s)))
            (is (= (map :photo (take 3 (:matches r))) (map :photo (:top_matches_preview s)))))))
      (testing "too small a pool is refused"
        (is (= 422 (:statusCode (call :post "/api/sessions" :token token-a :body {:area "golden"})))))
      (testing "a deleted session is gone"
        (is (= 200 (:statusCode (call :delete (at) :token token-a))))
        (is (= 404 (:statusCode (call :get (at) :token token-a))))))))

(deftest skipping-moves-on-without-ranking
  (seed!)
  (let [app (app)
        token (get-in (call app :get "/api/sessions") [:headers :X-Visitor-Token])
        sid (get-in (call app :post "/api/sessions" :token token :body {:area "parker"}) [:json :session_id])
        n (:json (call app :get (str "/api/sessions/" sid "/next") :token token))
        r (:json (call app :post (str "/api/sessions/" sid "/comparisons/" (:comparison_id n)) :token token :body {:choice "skip"}))]
    (is (= {:ok true :comparisons 0 :progress 0.0 :done false} r))
    (is (not= (:comparison_id n) (:comparison_id (:json (call app :get (str "/api/sessions/" sid "/next") :token token)))))
    (is (= [] (get-in (call app :get (str "/api/sessions/" sid "/results") :token token) [:json :matches])))))

(deftest visitors-keep-their-identity
  (let [app (app)
        r (call app :get "/api/sessions")
        token (get-in r [:headers :X-Visitor-Token])
        cookie (first (str/split (first (:cookies r)) #";"))]
    (testing "a cookie is enough, and isn't set again"
      (let [r (call app :get "/api/sessions" :cookie cookie)]
        (is (= token (get-in r [:headers :X-Visitor-Token])))
        (is (nil? (:cookies r)))))
    (testing "without it, the UI's copy brings the visitor and the cookie back"
      (let [r (call app :get "/api/sessions" :token token)]
        (is (= token (get-in r [:headers :X-Visitor-Token])))
        (is (str/starts-with? (first (:cookies r)) cookie))))
    (testing "every copy of the API signs alike"
      (is (= token (get-in (call (routes/handler tu/*sys*) :get "/api/sessions" :token token) [:headers :X-Visitor-Token]))))
    (testing "a forged or broken token is a new visitor"
      (doseq [bad [(str (first (str/split token #"\.")) ".0000") "." "x" ""]]
        (is (not= token (get-in (call app :get "/api/sessions" :token bad) [:headers :X-Visitor-Token])))))))

(deftest the-signing-secret-is-made-once
  (let [secrets (mapv deref (mapv (fn [_] (future (store/visitor-secret! (tu/store) visitor/new-secret))) (range 6)))]
    (is (= 1 (count (set secrets))))
    (is (= 64 (count (first secrets))))))

(deftest what-isnt-public-isnt-there
  (let [app (app)]
    (doseq [path ["/api/properties" "/api/properties/x" "/api/stats" "/internal/photos/x/file" "/health" "/" "/api"]]
      (is (= 404 (:statusCode (call app :get path))) path))
    (is (= 404 (:statusCode (call app :put "/api/sessions"))))
    (is (= 400 (:statusCode (call app :post "/api/sessions" :body [1]))))))
