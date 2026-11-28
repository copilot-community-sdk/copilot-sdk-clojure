(ns tool-integration
  "Implement a small catalog tool and distinguish lookup failure from permission denial."
  (:require [clojure.string :as str]
            [copilot.sdk.helpers :as h]
            [copilot.sdk :as copilot])
  (:import [java.util Locale]))

(def ^:private catalog
  {"clojure" "Clojure is a Lisp that runs on the JVM."
   "python" "Python is a general-purpose language."
   "rust" "Rust checks ownership at compile time."
   "javascript" "JavaScript runs in browsers and other hosts."
   "haskell" "Haskell is a purely functional language."})

(def default-languages ["clojure" "python" "rust" "unlisted"])

(defn- ask [session prompt]
  (println "You:" prompt)
  (let [answer (h/query!! session prompt)]
    (when (str/blank? answer) (throw (ex-info "The model returned no chat answer" {})))
    (println "Assistant:" answer)
    answer))

(defn- catalog-key [^String language] (.toLowerCase language Locale/ROOT))

(defn- lookup [language]
  (if-let [description (get catalog (catalog-key language))]
    {:result-type :success :text-result-for-llm description}
    {:result-type :failure :text-result-for-llm "No entry in the example catalog."}))

(defn- private-language? [language]
  (and (string? language) (= "private" (catalog-key language))))

(defn- run-lookup [client options queries]
  (let [calls (atom [])
        refusal (atom nil)
        tool {:name "lookup_language" :description "Look up a language in the demo catalog."
              :parameters {:type "object" :properties {:language {:type "string"}} :required ["language"]
                           :additionalProperties false}
              :handler (fn [{:keys [language]} _]
                         (let [result (lookup language)]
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
    (copilot/with-session [session client (assoc options :tools {:available-tools ["custom:lookup_language"] :definitions [tool]}
                                                 :permissions {:on-request permit})]
      (mapv (fn [[language prompt]]
              (reset! refusal nil)
              (let [before (count @calls)
                    answer (ask session prompt)
                    [kind tool-name args] @refusal]
                (when-not (if (private-language? language)
                            (and (= kind "custom-tool") (= tool-name (:name tool))
                                 (= #{:language} (set (keys args))) (private-language? (:language args))
                                 (= before (count @calls)))
                            (some #(= (catalog-key language) (catalog-key %)) (subvec @calls before)))
                  (throw (ex-info "The requested lookup or permission decision did not occur" {:language language})))
                answer))
            queries))))

(defn run [client-options session-options & languages]
  (copilot/with-client [client client-options]
    (run-lookup client session-options
                (mapv (fn [language] [language (str "Call lookup_language for " language
                                                    ". Report its description, or say it was not found. Do not retry.")])
                      (or (seq languages) default-languages)))))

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
