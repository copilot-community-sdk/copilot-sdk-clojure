(ns fixtures.optional-smoke
  "Provider selection checks that optional_smoke.py runs with an isolated home."
  (:require [byok-provider :as byok]
            [clojure.test :refer [deftest is run-tests testing]]
            [mcp-local-server :as mcp]
            [mcp-local-server-with-custom-tools :as mcp-custom]))

(deftest explicit-provider-selection
  (let [env {"COPILOT_DEMO_MODEL" "my-deployment"
             "COPILOT_DEMO_OPENAI_KEY" "test-openai" "COPILOT_DEMO_AZURE_KEY" "test-azure"
             "COPILOT_DEMO_ANTHROPIC_KEY" "test-anthropic"}]
    (doseq [[demo session-options] [["byok-provider" #'byok/session-options]
                                    ["mcp-local-server" #'mcp/session-options]
                                    ["mcp-local-server-with-custom-tools" #'mcp-custom/session-options]]]
      (testing demo
        (let [options #(session-options (assoc %1 "COPILOT_DEMO_BASE_URL" %2))]
          (doseq [[url name type key-var extra]
                  [["https://api.openai.com/v1" "openai" :openai "COPILOT_DEMO_OPENAI_KEY" {:wire-api :completions}]
                   ["https://test-resource.openai.azure.com" "azure" :azure "COPILOT_DEMO_AZURE_KEY" {:azure {:api-version "2024-10-21"}}]
                   ["https://api.anthropic.com" "anthropic" :anthropic "COPILOT_DEMO_ANTHROPIC_KEY" {}]
                   ["http://127.0.0.1:11434/v1" "local" :openai nil {:wire-api :completions}]]]
            (let [config (options env url)]
              (is (= (get-in config [:inference :providers])
                     [(cond-> (merge {:name name :provider-type type :base-url url} extra)
                        key-var (assoc :api-key (env key-var)))]))
              (is (= (:model config) (str name "/chat")))
              (is (= (get-in config [:inference :models])
                     [{:id "chat" :provider name :model-id "my-deployment" :wire-model "my-deployment"}])))
            (when key-var (is (thrown? Exception (options (dissoc env key-var) url)))))
          (doseq [url ["https://api.openai.com@example.invalid/v1" "http://api.anthropic.com"
                       "https://test.openai.azure.com.example.invalid" "https://test.openai.azure.com/other"
                       "http://127.0.0.1:11434/v1?key=fake"]]
            (is (thrown? Exception (options env url)))))))))

(defn -main []
  (try
    (let [{:keys [error fail]} (run-tests 'fixtures.optional-smoke)]
      (when-not (zero? (+ error fail)) (throw (ex-info "Provider configuration checks failed." {}))))
    (finally (shutdown-agents))))
