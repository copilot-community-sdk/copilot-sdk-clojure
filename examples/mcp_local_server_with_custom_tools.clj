(ns mcp-local-server-with-custom-tools
  "Combine a local Model Context Protocol (MCP) server with a Clojure tool. The
  model lists files with the server's tool and passes the names to
  summarize_files. Set COPILOT_DEMO_PYTHON to a trusted Python 3, and the model
  variables that byok-provider describes."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [copilot.sdk.helpers :as h]))

(defn- required [env k]
  (let [value (get env k)]
    (when (str/blank? value) (throw (ex-info (str "Set " k " for this demo.") {})))
    value))

(defn- session-options [env]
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

(def summarize-files
  {:name "summarize_files" :description "Summarize the names from list_files."
   :parameters {:type "object" :properties {:files {:type "array" :items {:type "string"}}} :required ["files"]}
   :handler (fn [{:keys [files]} _] (str (count files) " files: " (str/join ", " files) "."))})

(defn- approve-tools [{:keys [kind server-name tool-name]} {:keys [host-auto-approval-allowed?]}]
  (if (and host-auto-approval-allowed?
           (or (and (= kind "mcp") (= server-name "samples") (= tool-name "samples-list_files"))
               (and (= kind "custom-tool") (= tool-name "summarize_files"))))
    {:kind :attributed :result {:kind :approve-once}
     :decision-context {:source :host-policy :surface :sdk :outcome :auto-approved}}
    {:kind :reject}))

(defn- python
  "The runtime starts this command, so require an absolute path to a program."
  [env]
  (let [file (io/file (required env "COPILOT_DEMO_PYTHON"))]
    (when-not (and (.isAbsolute file) (.isFile file) (.canExecute file))
      (throw (ex-info "Set COPILOT_DEMO_PYTHON to the absolute path of a trusted Python 3." {})))
    (.getPath file)))

(defn -main []
  (let [env (System/getenv)
        dir (io/file "target/copilot-demo/mcp-samples")
        server {:type :stdio :command (python env)
                :args ["-I" "-S" (.getAbsolutePath (io/file (io/resource "fixtures/directory_server.py")))]
                :working-directory (.getAbsolutePath dir)
                :tools ["list_files"] :defer-tools :never :timeout 5000}
        options (assoc (session-options env)
                       :tools {:available-tools ["mcp:samples-list_files" "custom:summarize_files"] :definitions [summarize-files]}
                       :mcp {:servers {"samples" server}}
                       :permissions {:on-request approve-tools})
        prompt "Call list_files. Pass all returned names as the files array to summarize_files and report its summary."]
    (doseq [file ["garden.md" "weather.csv"]]
      (spit (doto (io/file dir file) io/make-parents) ""))
    (println "You:" prompt)
    (println "Assistant:" (h/query-once!! {:client {:mode :empty :base-directory "target/copilot-demo"}
                                           :session options}
                                          prompt))))
