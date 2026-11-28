(ns mcp-local-server
  "List files in a demo-owned directory with a read-only stdio MCP server."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def default-prompt "Call list_files and report the file names.")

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
     :tools {:available-tools []} :events {:streaming? true}
     :enable-config-discovery? false :github {:capi {:enabled? false}}}))

(defn- interpreter []
  (let [python (io/file (or (System/getenv "COPILOT_DEMO_PYTHON") ""))]
    (when-not (and (.isAbsolute python) (.isFile python) (.canExecute python))
      (throw (ex-info "Set COPILOT_DEMO_PYTHON to the absolute path of a trusted, installed Python 3." {})))
    (.getPath python)))

(defn run
  ([state-dir] (run state-dir default-prompt))
  ([state-dir prompt]
   (let [state-dir (.getCanonicalPath (java.io.File. state-dir))
         options (assoc (session-options (System/getenv)) :working-directory state-dir)
         python (interpreter)
         directory (Files/createDirectory (.toPath (io/file state-dir "mcp-samples"))
                                          (make-array FileAttribute 0))
         script (io/file (io/resource "fixtures/directory_server.py"))
         mcp-tool "samples-list_files"
         approved (atom {})
         authorize (fn [{:keys [kind server-name tool-name tool-call-id args]} _]
                     (if (and (string? tool-call-id) (= kind "mcp") (= server-name "samples")
                              (= tool-name mcp-tool) (= args {}))
                       (do (swap! approved assoc tool-call-id tool-name) {:kind :approve-once})
                       {:kind :reject}))]
     (doseq [file ["garden.md" "weather.csv"]]
       (Files/createFile (.resolve directory file) (make-array FileAttribute 0)))
     (println "Catalog model:" (:model options) "| deployment:" (get-in options [:inference :models 0 :wire-model]))
     (copilot/with-client [client {:mode :empty :base-directory state-dir
                                   :github {:use-logged-in-user? false}}]
       (copilot/with-session
         [session client (assoc options
                                :tools {:available-tools [(str "mcp:" mcp-tool)]}
                                :permissions {:on-request authorize}
                                :mcp {:servers {"samples" {:type :stdio :command python
                                                           :args ["-I" "-S" (.getAbsolutePath script)]
                                                           :working-directory (str directory)
                                                           :tools ["list_files"] :defer-tools :never :timeout 5000}}})]
         (println "You:" prompt)
         (let [answer (h/query!! session prompt)
               history (copilot/await!! (copilot/history session))
               completed (into #{} (for [{:keys [type data]} history
                                         :when (and (= type :copilot/tool.execution_complete) (:success data))]
                                     (get @approved (:tool-call-id data))))]
           (when (str/blank? answer) (throw (ex-info "The model returned no chat answer" {})))
           (println "Assistant:" answer)
           (when-not (= completed #{mcp-tool})
             (throw (ex-info "The model did not complete the requested tools." {:expected #{mcp-tool} :completed completed})))
           (println "Completed tools:" (str/join ", " (sort completed)))
           answer))))))

(defn -main
  ([state-dir] (-main state-dir default-prompt))
  ([state-dir prompt]
   (try
     (run state-dir prompt)
     (finally (shutdown-agents)))))
