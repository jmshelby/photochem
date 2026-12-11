(ns photochem.ui.subs
  (:require [re-frame.core :as rf]))

(doseq [k [:route :sessions :areas :filters :preview :preview-loading :compare :results
           :error :busy :chosen :loading-next]]
  (rf/reg-sub k (fn [db _] (get db k))))
