(ns empty-mode
  "Run one tenant's BYOK turn with an application-owned filesystem."
  (:require [clojure.string :as str]
            [copilot.sdk.helpers :as h]
            [copilot.sdk.tool-set :as tool-set])
  (:import [java.nio.charset StandardCharsets]
           [java.time Instant]))

(def default-prompt "What is 2+2? Answer in one sentence.")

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
     :events {:streaming? true} :enable-config-discovery? false :github {:capi {:enabled? false}}}))

;; This text-only store is a small example provider, not a production filesystem.
(defn- parent [path]
  (when-not (= "/" path)
    (let [i (str/last-index-of path "/")]
      (if (pos? (or i 0)) (subs path 0 i) "/"))))

(defn- below? [root path]
  (or (= root path) (str/starts-with? path (if (= "/" root) "/" (str root "/")))))

(defn- node [nodes path]
  (if (contains? nodes path) (get nodes path) (throw (ex-info "Missing virtual path" {:code "ENOENT"}))))

(defn- memory-provider [tree]
  (let [edit (fn [path f]
               (swap! tree
                      (fn [nodes]
                        (let [parents (take-while some? (rest (iterate parent path)))]
                          (assoc (reduce #(if (contains? %1 %2) %1 (assoc %1 %2 nil)) nodes parents)
                                 path (f (get nodes path)))))))
        entries (fn [path]
                  (let [nodes @tree]
                    (node nodes path)
                    (into [] (keep (fn [[p v]]
                                     (when (= path (parent p))
                                       {:name (subs p (inc (str/last-index-of p "/")))
                                        :type (if (nil? v) :directory :file)}))) nodes)))]
    {:read-file #(node @tree %) :exists #(contains? @tree %)
     :write-file (fn [path content _mode] (edit path (constantly content)))
     :append-file (fn [path content _mode] (edit path #(str % content)))
     :mkdir (fn [path recursive? _mode]
              (when-not recursive? (when-let [p (parent path)] (node @tree p)))
              (edit path identity))
     :stat (fn [path]
             (let [s (node @tree path) now (str (Instant/now))]
               {:is-file (string? s) :is-directory (nil? s)
                :size (if s (alength (.getBytes ^String s StandardCharsets/UTF_8)) 0)
                :birthtime now :mtime now}))
     :readdir #(mapv :name (entries %)) :readdir-with-types entries
     :rm (fn [path recursive? force?]
           (swap! tree (fn [nodes]
                         (when-not force? (node nodes path))
                         (when (and (not recursive?) (some #(= path (parent %)) (keys nodes)))
                           (throw (ex-info "Directory is not empty" {})))
                         (into {} (remove (fn [[p _]] (below? path p))) nodes))))
     :rename (fn [src dest]
               (swap! tree (fn [nodes]
                             (node nodes src)
                             (let [from (filter #(below? src %) (keys nodes))]
                               (into (apply dissoc nodes from)
                                     (map (fn [path] [(str dest (subs path (count src))) (get nodes path)]))
                                     from)))))}))

(defn run
  ([state-dir] (run state-dir default-prompt))
  ([state-dir prompt]
   (let [state-dir (.getCanonicalPath (java.io.File. state-dir))
         provider (memory-provider (atom {"/" nil}))
         options (assoc (session-options (System/getenv))
                        :working-directory "/"
                        :state {:create-session-fs-provider provider}
                        :tools {:available-tools tool-set/isolated}
                        :permissions {:on-request (constantly {:kind :reject})})]
     (println "Catalog model:" (:model options) "| storage: in-memory | tools: session-bounded")
     (try
       (let [config {:client {:mode :empty :base-directory state-dir :github {:use-logged-in-user? false}
                              :session-fs {:initial-cwd "/" :session-state-path "/session" :conventions "posix"}}
                     :session options}
             answer (h/with-conversation [session config]
                      (println "You:" prompt)
                      (let [text (h/query!! session prompt)]
                        (when (str/blank? text) (throw (ex-info "The model returned no chat answer" {})))
                        (println "Assistant:" text)
                        text))]
         (when-not ((:exists provider) "/session/events.jsonl")
           (throw (ex-info "The tenant store did not receive the session journal." {})))
         (println "The application stored this tenant's journal in memory.")
         answer)
       (finally ((:rm provider) "/session" true true))))))

(defn -main
  ([state-dir] (-main state-dir default-prompt))
  ([state-dir prompt]
   (try
     (run state-dir prompt)
     (finally (shutdown-agents)))))
