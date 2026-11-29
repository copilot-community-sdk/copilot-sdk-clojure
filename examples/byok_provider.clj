(ns byok-provider
  "Use your own model endpoint instead of a GitHub Copilot account. A named
  provider and model catalog select the endpoint; the client does not sign in.
  Set COPILOT_DEMO_BASE_URL, COPILOT_DEMO_MODEL and the provider's key variable."
  (:require [clojure.string :as str]
            [copilot.sdk.helpers :as h]))

(defn- required [env k]
  (let [value (get env k)]
    (when (str/blank? value) (throw (ex-info (str "Set " k " for this demo.") {})))
    value))

(defn session-options [env]
  (let [model (required env "COPILOT_DEMO_MODEL")
        url (required env "COPILOT_DEMO_BASE_URL")
        provider (cond
                   (= url "https://api.openai.com/v1")
                   {:name "openai" :provider-type :openai :wire-api :completions
                    :api-key (required env "COPILOT_DEMO_OPENAI_KEY")}

                   (= url "https://api.anthropic.com")
                   {:name "anthropic" :provider-type :anthropic
                    :api-key (required env "COPILOT_DEMO_ANTHROPIC_KEY")}

                   (re-matches #"https://[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.openai\.azure\.com" url)
                   {:name "azure" :provider-type :azure :azure {:api-version "2024-10-21"}
                    :api-key (required env "COPILOT_DEMO_AZURE_KEY")}

                   (re-matches #"http://127\.0\.0\.1:[0-9]{1,5}/v1" url)
                   {:name "local" :provider-type :openai :wire-api :completions}

                   :else (throw (ex-info "Unsupported COPILOT_DEMO_BASE_URL. Use the exact OpenAI or Anthropic API URL, an HTTPS Azure OpenAI resource host, or http://127.0.0.1:PORT/v1." {})))
        provider-name (:name provider)]
    {:model (str provider-name "/chat")
     :inference {:providers [(assoc provider :base-url url)]
                 :models [{:provider provider-name :id "chat" :model-id model :wire-model model}]}
     :tools {:available-tools []} :github {:capi {:enabled? false}}}))

(defn -main []
  (let [options (session-options (System/getenv))
        prompt "What is 2+2? Answer in one sentence."]
    (println "Model:" (:model options))
    (println "You:" prompt)
    (println "Assistant:" (h/query-once!! {:client {:mode :empty :base-directory "target/copilot-demo"}
                                           :session options}
                                          prompt))))
