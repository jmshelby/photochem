(ns photochem.store.codec-test
  (:require [clojure.test :refer [deftest is testing]]
            [photochem.store.codec :as codec])
  (:import (java.time Instant)))

(defn- round-trip [m] (codec/<-item (codec/->item m)))

(deftest plain-values-round-trip
  (let [m {:s "x" :empty "" :long 500000 :neg -3 :double 2.5 :yes true :no false
           :coordinates [-104.99 39.74] :nested {:k 1 :deeper {:list [{:a 1} {:a 2}]}}
           :tags #{"a" "b"} :none [] :no-keys {}}]
    (is (= m (round-trip m)))))

(deftest numbers-come-back-as-longs-or-doubles
  (is (instance? Long (:n (round-trip {:n (int 3)}))))
  (is (instance? Double (:n (round-trip {:n 2.5}))))
  (testing "DynamoDB drops a trailing .0, so whole doubles come back as longs"
    (is (= 2 (:n (round-trip {:n 2.0})))))
  (is (= 1.0E-7 (:n (round-trip {:n 1.0E-7})))))

(deftest keywords-become-strings
  (is (= {:status "active" :tags #{"x"}} (round-trip {:status :active :tags #{:x}}))))

(deftest map-keys-survive-punctuation
  (is (= {:m {:bedroom:primary 1 :a/b 2}} (round-trip {:m {"bedroom:primary" 1 :a/b 2}}))))

(deftest instants-become-sortable-strings
  (let [whole (Instant/parse "2026-01-01T00:00:00Z")
        later (Instant/parse "2026-01-01T00:00:00.5Z")]
    (is (= "2026-01-01T00:00:00.000000Z" (:at (round-trip {:at whole}))))
    (is (neg? (compare (codec/instant-str whole) (codec/instant-str later))))))

(deftest nils-and-empty-sets-are-left-out
  (is (= {:a 1 :m {:c 2}} (round-trip {:a 1 :b nil :s #{} :m {:c 2 :d nil}}))))

(deftest unknown-types-are-rejected
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Can't store" (codec/->item {:o (Object.)}))))
