(ns permission-policy
  "Deny access to a private catalog entry before the custom tool executes."
  (:require [clojure.string :as str]
            [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h])
  (:import [java.util Locale]))

(def default-prompt
  "Call lookup_language for private. If denied, report that and stop.")

(def ^:private catalog
  {"clojure" "Clojure is a Lisp that runs on the JVM."
   "python" "Python is a general-purpose language."
   "rust" "Rust checks ownership at compile time."
   "javascript" "JavaScript runs in browsers and other hosts."
   "haskell" "Haskell is a purely functional language."})

(defn- catalog-key [^String language] (.toLowerCase language Locale/ROOT))

(defn- private-language? [language]
  (and (string? language) (= "private" (catalog-key language))))

(defn run
  ([client-options session-options] (run client-options session-options default-prompt))
  ([client-options session-options prompt]
   (let [calls (atom [])
         refusal (atom nil)
         tool {:name "lookup_language" :description "Look up a language in the demo catalog."
               :parameters {:type "object" :properties {:language {:type "string"}} :required ["language"]
                            :additionalProperties false}
               :handler (fn [{:keys [language]} _]
                          (let [description (get catalog (catalog-key language))
                                result (if description
                                         {:result-type :success :text-result-for-llm description}
                                         {:result-type :failure :text-result-for-llm "No entry in the example catalog."})]
                            (swap! calls conj language)
                            (println "lookup_language:" language "=>" (:result-type result))
                            result))}
         permit (fn [{:keys [kind tool-name args]} _]
                  (if (and (= kind "custom-tool") (= tool-name (:name tool)) (= #{:language} (set (keys args)))
                           (string? (:language args)) (not (private-language? (:language args))))
                    {:kind :approve-once}
                    (do (reset! refusal [kind tool-name args])
                        (println "Permission denied:" tool-name)
                        {:kind :reject :feedback "The private catalog is not available."})))]
     (copilot/with-client [client client-options]
       (copilot/with-session
         [session client (assoc session-options :tools {:available-tools ["custom:lookup_language"] :definitions [tool]}
                                :permissions {:on-request permit})]
         (println "You:" prompt)
         (let [answer (h/query!! session prompt)
               [kind tool-name args] @refusal]
           (when (str/blank? answer) (throw (ex-info "The model returned no chat answer" {})))
           (println "Assistant:" answer)
           (when-not (and (= kind "custom-tool") (= tool-name (:name tool))
                          (= #{:language} (set (keys args))) (private-language? (:language args))
                          (empty? @calls))
             (throw (ex-info "The requested lookup or permission decision did not occur" {:language "private"})))
           answer))))))

(defn -main [state-dir & args]
  (try
    (let [state-dir (.getCanonicalPath (java.io.File. state-dir))
          model (not-empty (System/getenv "COPILOT_DEMO_MODEL"))
          options (cond-> {:working-directory state-dir :tools {:available-tools []}
                           :enable-config-discovery? false :github {:telemetry-enabled? false}}
                    model (assoc :model model))
          client-options {:mode :empty :base-directory state-dir
                          :github {:use-logged-in-user? true}}]
      (apply run client-options options args))
    (finally (shutdown-agents))))
