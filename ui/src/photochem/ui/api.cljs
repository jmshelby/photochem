(ns photochem.ui.api
  "fetch-based re-frame effect. Keeps the anonymous visitor token in localStorage and sends it
   with every request, so a cleared cookie doesn't lose the visitor's sessions."
  (:require [re-frame.core :as rf]))

(def token-key "photochem.visitor")

(defn- token [] (try (.getItem js/localStorage token-key) (catch :default _ nil)))
(defn- save-token! [t] (when t (try (.setItem js/localStorage token-key t) (catch :default _ nil))))

(defn request [{:keys [method url body on-success on-failure]}]
  (let [headers (cond-> #js {"Accept" "application/json"}
                  body (doto (aset "Content-Type" "application/json"))
                  (token) (doto (aset "X-Visitor-Id" (token))))]
    (-> (js/fetch url (clj->js (cond-> {:method (name (or method :get))
                                        :credentials "same-origin"
                                        :headers headers}
                                 body (assoc :body (js/JSON.stringify (clj->js body))))))
        (.then (fn [resp]
                 (save-token! (.get (.-headers resp) "X-Visitor-Token"))
                 (-> (.json resp)
                     (.catch (fn [_] #js {}))
                     (.then (fn [data]
                              (let [d (js->clj data :keywordize-keys true)]
                                (if (.-ok resp)
                                  (when on-success (rf/dispatch (conj on-success d)))
                                  (when on-failure (rf/dispatch (conj on-failure (assoc d :status (.-status resp))))))))))))
        (.catch (fn [e]
                  (when on-failure (rf/dispatch (conj on-failure {:error (str "Network error: " (.-message e))}))))))))

(rf/reg-fx :fetch request)
(rf/reg-fx :fetch-many (fn [reqs] (doseq [r reqs] (request r))))
