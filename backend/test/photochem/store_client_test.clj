(ns ^:integration photochem.store-client-test
  "The DynamoDB operations under photochem.store, against the emulator."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [photochem.store.client :as client]
            [photochem.test-util :as tu])
  (:import (software.amazon.awssdk.services.dynamodb DynamoDbClient)))

(use-fixtures :once tu/with-store)
(use-fixtures :each tu/empty-table)

(defn- item [pk & [m]] (merge {:PK pk :SK "META"} m))
(defn- key-of [pk] {:PK pk :SK "META"})

(deftest retries-a-failing-call-as-often-as-configured
  (let [retries (fn [cfg] (let [{:keys [^DynamoDbClient ddb]} (client/connect (merge {:table "t" :region "us-east-1"} cfg))]
                            (try (-> ddb .serviceClientConfiguration .overrideConfiguration .retryStrategy .get .maxAttempts)
                                 (finally (.close ddb)))))]
    (is (= 10 (retries {:max-attempts 10})))
    (is (= 3 (retries {})) "the SDK's standard number without the setting")
    (is (= 10 (get-in (tu/test-config) [:store :max-attempts])) "the setting")))

(deftest get-items-reads-many-keys-in-batches
  (let [pks (mapv #(str "K#" %) (range 230))]
    (run! #(client/put! (tu/store) (item % {:n 1})) pks)
    (let [found (client/get-items (tu/store) (concat (map key-of pks) [(key-of "K#missing")]))]
      (is (= 230 (count found)) "missing keys are left out")
      (is (= (set pks) (set (map :PK found))) "keys are kept so callers can match them up")
      (is (every? #(= 1 (:n %)) found)))
    (is (= [] (client/get-items (tu/store) [])))))

(deftest get-items-ignores-repeated-keys
  (client/put! (tu/store) (item "K#a"))
  (is (= 1 (count (client/get-items (tu/store) [(key-of "K#a") (key-of "K#a")])))))

(deftest or-and-less-than-conditions
  (let [k (key-of "LEASE#x")
        take! (fn [owner now]
                (try (client/update! (tu/store) k {:set {:owner owner :until (+ now 10)}
                                                   :if [:or [:not-exists :PK] [:< :until now] [:= :owner owner]]})
                     true
                     (catch clojure.lang.ExceptionInfo e
                       (if (client/conflict? e) false (throw e)))))]
    (is (take! "a" 100) "nobody holds it")
    (is (not (take! "b" 105)) "held by a")
    (is (take! "a" 105) "a renews its own")
    (is (take! "b" 120) "a's ran out")))

(deftest delete-can-be-conditional
  (client/put! (tu/store) (item "LEASE#y" {:owner "a"}))
  (is (thrown? clojure.lang.ExceptionInfo (client/delete! (tu/store) (key-of "LEASE#y") {:if [:= :owner "b"]})))
  (is (some? (client/get-item (tu/store) (key-of "LEASE#y"))))
  (client/delete! (tu/store) (key-of "LEASE#y") {:if [:= :owner "a"]})
  (is (nil? (client/get-item (tu/store) (key-of "LEASE#y")))))

(deftest query-newest-first-with-a-limit
  (doseq [i (range 5)]
    (client/put! (tu/store) {:PK "P#q" :SK (str "S#" i)}))
  (testing "a limit smaller than a page"
    (is (= ["S#4" "S#3"] (map :SK (client/query (tu/store) "P#q" {:desc? true :limit 2 :with-keys? true})))))
  (is (= ["S#0" "S#1" "S#2" "S#3" "S#4"] (map :SK (client/query (tu/store) "P#q" {:with-keys? true})))))
