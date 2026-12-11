(ns photochem.classify.backends.openai-compat
  "OpenAI-style /v1/chat/completions with image input: LM Studio, llama.cpp server, vLLM,
   MLX servers or hosted APIs. Config: {:url :model :api-key :prompt :image-width :timeout-ms}"
  (:require [hato.client :as hc]
            [photochem.classify.protocol :as p]
            [photochem.classify.vlm :as vlm]
            [photochem.util :as u]))

(defrecord OpenAICompat [id url model api-key prompt image-width timeout-ms]
  p/Classifier
  (classify [_ _photo image-bytes ctx]
    (let [img (vlm/image-b64 image-bytes image-width)
          body {:model model :temperature 0 :max_tokens 200
                :response_format {:type "json_schema"
                                  :json_schema {:name "room" :schema vlm/schema}}
                :messages [{:role "user"
                            :content [{:type "text" :text (vlm/render-prompt prompt ctx)}
                                      {:type "image_url" :image_url {:url (str "data:image/jpeg;base64," img)}}]}]}]
      (vlm/with-retry 2
        (fn []
          (let [resp (hc/post (str url "/v1/chat/completions")
                              {:body (u/->json body) :content-type :json :as :string
                               :headers (cond-> {} api-key (assoc "Authorization" (str "Bearer " api-key)))
                               :timeout (or timeout-ms 120000) :throw-exceptions? false})]
            (when-not (= 200 (:status resp))
              (throw (ex-info (str "OpenAI-compatible HTTP " (:status resp)) {:body (:body resp)})))
            (vlm/parse-result (get-in (u/<-json (:body resp)) [:choices 0 :message :content]))))))))

(defn create [id {:keys [url model api-key prompt image-width timeout-ms]}]
  (->OpenAICompat id url model api-key (or prompt "prompts/room-v1.txt") image-width timeout-ms))
