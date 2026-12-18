(ns photochem.crawl-http-test
  (:require [clojure.test :refer [deftest is]]
            [hato.client :as hc]
            [photochem.crawl.http :as http]))

(defn- client [] (http/create {:user-agent "test" :rate {:default 1000.0}}))

(defn- try-request [h url]
  (try (http/request h {:url url}) (catch clojure.lang.ExceptionInfo e e)))

(deftest counts-requests-per-host
  (let [h (client)]
    (with-redefs [hc/request (fn [{:keys [url]}] {:status (if (re-find #"missing" url) 404 200) :body "ok"})]
      (dotimes [_ 3] (http/request h {:url "https://a.example/x"}))
      (try-request h "https://b.example/missing"))
    (let [s (http/stats h)]
      (is (= 3 (get-in s ["a.example" :requests])))
      (is (= {"200" 3} (get-in s ["a.example" :statuses])))
      (is (= {"404" 1} (get-in s ["b.example" :statuses]))))))

(deftest repeated-403s-block-the-host
  (let [h (client)]
    (with-redefs [hc/request (fn [_] {:status 403 :body ""})]
      (let [errors (vec (repeatedly 4 #(try-request h "https://a.example/x")))]
        (is (= [false false true true] (map http/blocked? errors)))
        (is (= 3 (get-in (http/stats h) ["a.example" :requests])) "the circuit stops sending")))))

(deftest a-success-resets-the-count
  (let [h (client)
        statuses (atom [403 403 200 403])]
    (with-redefs [hc/request (fn [_] {:status (ffirst (swap-vals! statuses rest)) :body ""})]
      (is (not-any? http/blocked? (repeatedly 4 #(try-request h "https://a.example/x")))))))
