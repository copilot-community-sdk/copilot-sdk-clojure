(ns github.copilot-sdk.native-certification-test
  (:require [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- read-ledger [file]
  (edn/read-string (slurp (io/resource (str "resources/" file)))))

(defn- ledger [] (read-ledger "native_2_0_1_contracts.edn"))

(defn- declared-types [{:keys [type-exports option-type-exports]}]
  (concat option-type-exports (mapcat val type-exports)))

(deftest catalog-has-one-disposition-per-declaration
  (let [{:keys [option-fields option-type-exports field-legend root-values methods reading gaps] :as data} (ledger)]
    (is (every? option-fields option-type-exports))
    (is (apply distinct? (declared-types data)))
    (doseq [[owner groups] option-fields]
      (testing (str owner)
        (is (every? field-legend (keys groups)))
        (is (apply distinct? (mapcat val groups)))))
    (doseq [[member [classification status target]] (concat root-values (mapcat val methods))]
      (testing (str member)
        (is (contains? (:classes reading) classification))
        (is (contains? (:status reading) status))
        (is (some? target))))
    (is (apply distinct? (map :id gaps)))
    (is (every? #(and (seq (:node %)) (seq (:why %))) gaps))))

(defn- output! [& cmd]
  (let [{:keys [exit out err]} (apply shell/sh cmd)]
    (when-not (zero? exit)
      (throw (ex-info (str "Cannot verify pinned inventory: " err) {:command cmd :exit exit})))
    out))

;; This is a reader for the pinned re-export and declaration syntax, not a
;; TypeScript parser. Compare names rather than trusting a changed line count.
(defn- re-exports [source]
  (reduce (fn [result [_ type-only body]]
            (reduce (fn [result raw]
                      (let [[a b] (str/split (str/trim raw) #"\s+")]
                        (update result (if (or type-only (= a "type")) :types :values)
                                conj (symbol (or b a)))))
                    result
                    (remove str/blank? (str/split body #","))))
          {:types #{} :values #{}}
          (re-seq #"(?ms)^export (type )?\{([^}]+)\} from \"\./[^\"]+\";" source)))

(defn- declaration-body [source owner]
  (let [pattern (re-pattern (str "(?ms)^(?:export )?(?:interface|type) " owner
                                 "\\b[^\\n{]*\\{\\n(.*?)\\n\\}"))]
    (or (second (re-find pattern source)) "")))

(defn- direct-fields [source owner indent]
  (into #{} (map (comp symbol second))
        (re-seq (re-pattern (str "(?m)^ {" indent "}(?:readonly )?(\\w+)\\??[:(]"))
                (declaration-body source owner))))

(defn- public-members [source owner]
  (let [body (second (re-find (re-pattern (str "(?ms)^export class " owner "\\b[^\\n]*\\{(.*?)\\n\\}")) source))]
    (into #{}
          (keep (fn [[_ doc member]]
                  (when-not (str/includes? (or doc "") "@internal")
                    (symbol (str/replace member #"^\[|\]$" "")))))
          (re-seq #"(?ms)(?:^    (/\*\*(?:(?!\*/).)*\*/)\s*\n)?^    (?:(?:public|async|get|set|static|readonly) +)*(\[Symbol\.asyncDispose\]|\w+)(?:<[^>\n]+>)?[(=:]"
                  (or body "")))))

(defn- discrepancies [catalog source]
  {:not-in-catalog (set/difference source catalog)
   :not-in-source (set/difference catalog source)})

(defn- union-variants [source owner]
  (into #{} (map (comp symbol second))
        (re-seq #"\|\s*(\w+)" (second (re-find (re-pattern (str "(?ms)^export type " owner " =\\n(.*?);")) source)))))

(deftest pinned-2-0-3-declarations-match-the-classified-delta
  (when (= "true" (System/getenv "COPILOT_UPSTREAM_VALIDATION"))
    (let [{:keys [tag commit runtime protocol added-root-types added-option-fields payload-fields
                  package-entrypoints event-source-blob baseline-tag added-node-event-variants selected-option-id-variants]}
          (edn/read-string (slurp (io/resource "resources/native_2_0_3_delta.edn")))
          base (ledger)
          repo (str/trim (output! "bash" ".github/skills/update-upstream/scripts/resolve-upstream.sh"))
          git (fn [& args] (apply output! "git" "-C" repo args))
          show (fn [pin path] (git "show" (str pin ":" path)))
          src #(show commit (str "nodejs/src/" % ".ts"))
          types (src "types")
          old-types (show (get-in base [:upstream :commit]) "nodejs/src/types.ts")
          rpc (src "generated/rpc")
          decisions (re-seq #"\bPermissionDecision\w+" (second (re-find #"(?ms)^export type PermissionDecision =\n(.*?);" rpc)))
          root (re-exports (src "index"))
          package (json/read-str (show commit "nodejs/package.json"))]
      (is (= (str/trim (git "rev-parse" (str tag "^{commit}"))) commit))
      (is (= (get-in base [:upstream :tag]) baseline-tag))
      (is (= (get package "copilotCliVersion") runtime))
      (is (= (get (json/read-str (show commit "sdk-protocol-version.json")) "version") protocol))
      (is (= (set (keys (get package "exports"))) package-entrypoints))
      (is (= (str/trim (git "rev-parse" (str commit ":nodejs/src/generated/session-events.ts"))) event-source-blob))
      (is (= (union-variants (src "generated/session-events") 'SessionEvent)
             (into (union-variants (show baseline-tag "nodejs/src/generated/session-events.ts") 'SessionEvent)
                   added-node-event-variants)))
      (is (= (:values root) (set (keys (:root-values base)))))
      (is (= (:types root) (into (set (declared-types base)) (mapcat val added-root-types))))
      (is (= (into #{} (comp (map symbol) (filter #(contains? (direct-fields rpc % 2) 'selectedOptionId))) decisions)
             selected-option-id-variants))
      (is (apply distinct? (mapcat val added-root-types)))
      (doseq [[owner fields] (:option-fields base)]
        (is (= (direct-fields types owner 4)
               (into (set (mapcat val fields)) (keys (get added-option-fields owner)))) (name owner)))
      (doseq [[owner added] payload-fields]
        (is (= (direct-fields types owner 4)
               (into (direct-fields old-types owner 4) (keys added))) (name owner)))
      (doseq [[owner file] {'CopilotClient "client" 'CopilotSession "session"}]
        (is (= (public-members (src file) owner)
               (set (for [[member [class]] (get-in base [:methods owner]) :when (not= class :internal)] member)))
            (name owner)))
      (is (= (re-exports (src "extension"))
             (re-exports (show (get-in base [:upstream :commit]) "nodejs/src/extension.ts")))))))

(deftest pinned-2-0-4-declarations-match-the-classified-delta
  (when (= "true" (System/getenv "COPILOT_UPSTREAM_VALIDATION"))
    (let [{:keys [baseline tag snapshot-tag commit release protocol added-root-types removed-root-types
                  added-option-fields added-event-fields event-source-blob permission-unions]}
          (read-ledger "native_2_0_4_delta.edn")
          old (:commit (read-ledger baseline))
          repo (str/trim (output! "bash" ".github/skills/update-upstream/scripts/resolve-upstream.sh"))
          git (fn [& args] (apply output! "git" "-C" repo args))
          show (fn [pin path] (git "show" (str pin ":" path)))
          src (fn [pin file] (show pin (str "nodejs/src/" file ".ts")))
          root (re-exports (src commit "index")) prev (re-exports (src old "index"))
          types (src commit "types") old-types (src old "types")
          events (src commit "generated/session-events") old-events (src old "generated/session-events")
          rpc (src commit "generated/rpc")
          package (json/read-str (show commit "nodejs/package.json"))]
      (doseq [ref [tag snapshot-tag]] (is (= (str/trim (git "rev-parse" (str ref "^{commit}"))) commit)))
      (is (= (json/read-str (second (re-find #"(?m)^SDK-Release-Identity: (.+)$" (git "show" "-s" "--format=%B" commit))))
             release))
      (is (= (get package "copilotCliVersion") (release "runtimeVersion")))
      (is (= (get (json/read-str (show commit "sdk-protocol-version.json")) "version") protocol))
      (is (= (set (keys (get package "exports"))) (:package-entrypoints (read-ledger baseline))))
      (is (= (:values root) (:values prev)))
      (is (= (discrepancies (:types prev) (:types root))
             {:not-in-catalog (set (mapcat val added-root-types)) :not-in-source (set (mapcat val removed-root-types))}))
      (is (apply distinct? (mapcat val added-root-types)))
      (doseq [owner (keys (:option-fields (ledger)))]
        (is (= (direct-fields types owner 4)
               (into (direct-fields old-types owner 4) (keys (get added-option-fields owner)))) (str owner)))
      (doseq [[owner file] {'CopilotClient "client" 'CopilotSession "session"}]
        (is (= (public-members (src commit file) owner) (public-members (src old file) owner)) (str owner)))
      (doseq [file ["extension" "ffiRuntimeHost" "toolSet" "workflow" "host" "installationConfirmation"]]
        (is (= (src commit file) (src old file)) file))
      (doseq [type ["ProtocolExternalToolExposure" "SessionLifecycleMode"]]
        (is (str/includes? rpc (str "/** @experimental */\nexport type " type " ="))))
      (is (= (str/trim (git "rev-parse" (str commit ":nodejs/src/generated/session-events.ts"))) event-source-blob))
      (is (= (union-variants events 'SessionEvent) (union-variants old-events 'SessionEvent)))
      (doseq [[owner fields] added-event-fields]
        (is (= (direct-fields events owner 2) (into (direct-fields old-events owner 2) (keys fields))) (str owner)))
      (doseq [[owner variant] permission-unions]
        (let [source (if (str/starts-with? (name owner) "PermissionDecision") rpc events)
              variants (union-variants source owner)]
          (is (contains? variants variant))
          (is (not-any? #(str/ends-with? (name %) "ExtensionPermissionAccess") variants)))))))

(defn- check-exports! [previous current added removed]
  (is (= (discrepancies previous current)
         {:not-in-catalog (set (mapcat val added)) :not-in-source (set (mapcat val removed))}))
  (doseq [groups [added removed] :when (seq groups)]
    (is (apply distinct? (mapcat val groups)))))

(defn- check-fields! [previous current indent owners added]
  (doseq [owner (into (set owners) (keys added))]
    (is (= (discrepancies (direct-fields previous owner indent) (direct-fields current owner indent))
           {:not-in-catalog (set (keys (get added owner))) :not-in-source #{}}) (str owner))))

(defn- check-pinned-delta! [file unchanged-files]
  (when (= "true" (System/getenv "COPILOT_UPSTREAM_VALIDATION"))
    (let [{:keys [baseline tag snapshot-tag commit release protocol added-root-types removed-root-types
                  added-root-values removed-root-values added-methods added-option-fields added-extension-types
                  added-event-variants added-event-fields added-event-types added-event-aliases event-source-blob]}
          (read-ledger file)
          old (:commit (read-ledger baseline))
          repo (str/trim (output! "bash" ".github/skills/update-upstream/scripts/resolve-upstream.sh"))
          git (fn [& args] (apply output! "git" "-C" repo args))
          show (fn [pin path] (git "show" (str pin ":" path)))
          src (fn [pin file] (show pin (str "nodejs/src/" file ".ts")))
          root (re-exports (src commit "index")) prev (re-exports (src old "index"))
          types (src commit "types") old-types (src old "types")
          events (src commit "generated/session-events") old-events (src old "generated/session-events")
          interfaces #(into #{} (map (comp symbol second)) (re-seq #"(?m)^export interface (\w+)" %))
          aliases #(into #{} (map (comp symbol second)) (re-seq #"(?m)^export type (\w+)" %))
          package (json/read-str (show commit "nodejs/package.json"))]
      (doseq [ref [tag snapshot-tag]] (is (= (str/trim (git "rev-parse" (str ref "^{commit}"))) commit)))
      (is (= (json/read-str (second (re-find #"(?m)^SDK-Release-Identity: (.+)$" (git "show" "-s" "--format=%B" commit))))
             release))
      (is (= (get package "copilotCliVersion") (release "runtimeVersion")))
      (is (= (get (json/read-str (show commit "sdk-protocol-version.json")) "version") protocol))
      (is (= (get package "exports") (get (json/read-str (show old "nodejs/package.json")) "exports")))
      (is (str/blank? (git "ls-tree" commit "--" "nodejs/test" "nodejs/tests")))
      (check-exports! (:values prev) (:values root) added-root-values removed-root-values)
      (check-exports! (:types prev) (:types root) added-root-types removed-root-types)
      (let [before (re-exports (src old "extension")) after (re-exports (src commit "extension"))]
        (is (= (:values before) (:values after)))
        (check-exports! (:types before) (:types after) added-extension-types nil))
      (check-fields! old-types types 4 (keys (:option-fields (ledger))) added-option-fields)
      (doseq [[owner file] {'CopilotClient "client" 'CopilotSession "session"}]
        (is (= (public-members (src commit file) owner)
               (into (public-members (src old file) owner) (keys (get added-methods owner)))) (str owner)))
      (doseq [file unchanged-files]
        (is (= (src commit file) (src old file)) file))
      (is (str/includes? (src commit "ffiRuntimeHost") "owned_host_connection_admit"))
      (is (= (str/trim (git "rev-parse" (str commit ":nodejs/src/generated/session-events.ts"))) event-source-blob))
      (check-exports! (union-variants old-events 'SessionEvent) (union-variants events 'SessionEvent) added-event-variants nil)
      (check-exports! (aliases old-events) (aliases events) added-event-aliases nil)
      (is (= (discrepancies (interfaces old-events) (interfaces events))
             {:not-in-catalog (set (keys added-event-types)) :not-in-source #{}}))
      (check-fields! old-events events 2 (interfaces old-events) added-event-fields)
      (is (= (direct-fields events 'ResponsesTextFormat 2) #{'format 'initialFormat}))
      {:types types :old-types old-types :events events :old-events old-events
       :rpc (src commit "generated/rpc") :old-rpc (src old "generated/rpc")})))

(deftest pinned-2-0-6-declarations-match-the-classified-delta
  (check-pinned-delta! "native_2_0_6_delta.edn"
                       ["session" "extension" "toolSet" "workflow" "host" "installationConfirmation"]))

(defn- experimental? [source member]
  (let [owner (namespace member)
        body (if owner (declaration-body source owner) source)
        pattern (str "(?s)@experimental(?:(?!\\*/).)*\\*/\\s*" (when-not owner "export interface ") (name member) "\\b")]
    (boolean (re-find (re-pattern pattern) body))))

(deftest pinned-2-0-16-declarations-match-the-classified-delta
  (let [file "native_2_0_16_delta.edn"
        {:keys [release added-rpc-fields promoted]} (read-ledger file)
        aliases (:aliases (edn/read-string (slurp "deps.edn")))]
    (is (= (str/trim (slurp ".copilot-schema-version")) (release "runtimeVersion")))
    (doseq [platform ["darwin-arm64" "linux-x64"]]
      (is (= (get-in aliases [(keyword (str "native-" platform)) :extra-deps
                              (symbol (str "com.microsoft/copilot-sdk-runtime$" platform)) :mvn/version])
             (release "sdkVersion"))))
    (when-let [{:keys [types old-types events old-events rpc old-rpc]}
               (check-pinned-delta! file ["toolSet" "installationConfirmation" "sessionFsProvider" "providerConfiguration"])]
      (is (str/includes? types "disableBypassPermissionsMode?: boolean | string;"))
      (is (str/includes? (declaration-body types 'ResumeSessionFilesystemOptions) "trustWorkingDirectory?: \"session\";"))
      (is (= (direct-fields types 'ImageGenerationConfig 4) #{'enabled 'watermark 'saveToDisk}))
      (is (= (direct-fields events 'PermissionApprovalPolicy 2) #{'hostAutoApprovalAllowed 'canAcceptAssistedApproval}))
      (doseq [member (:stable promoted)]
        (let [event? (str/starts-with? (str member) "ToolExecution")]
          (is (experimental? (if event? old-events old-types) member) (str member))
          (is (not (experimental? (if event? events types) member)) (str member))))
      (check-fields! old-rpc rpc 2 ['ModelSwitchToResult 'ModelCapabilitiesOverride 'ModelCapabilitiesOverrideSupports
                                    'PermissionDecisionRequest 'PermissionDecisionContext] added-rpc-fields)
      (doseq [owner '[PermissionDecision PermissionDecisionApproveForSessionApproval PermissionDecisionApproveForLocationApproval]]
        (let [variants (union-variants rpc owner)]
          (is (= variants (union-variants old-rpc owner)) (str owner))
          (check-fields! old-rpc rpc 2 variants {})))
      (doseq [owner '[PermissionRequest PermissionPromptRequest UserToolSessionApproval]]
        (is (= (union-variants events owner) (union-variants old-events owner)) (str owner))))))

(deftest pinned-upstream-declarations-match-catalog
  (when (= "true" (System/getenv "COPILOT_UPSTREAM_VALIDATION"))
    (let [{:keys [upstream root-values methods option-fields other-entrypoints type-exports gaps] :as data} (ledger)
          repo (str/trim (output! "bash" ".github/skills/update-upstream/scripts/resolve-upstream.sh"))
          git (fn [& args] (apply output! "git" "-C" repo args))
          pin (:commit upstream)
          show #(git "show" (str pin ":" %))
          index (show "nodejs/src/index.ts")
          types (show "nodejs/src/types.ts")
          exports (re-exports index)
          match! (fn [catalog source]
                   (is (= catalog source) (pr-str (discrepancies catalog source))))]
      (is (= pin (str/trim (git "rev-parse" (str (:tag upstream) "^{commit}")))))
      (match! (set (keys root-values)) (:values exports))
      (match! (set (declared-types data)) (:types exports))
      (let [{:keys [values types additional-type-family]} (:extension other-entrypoints)
            source (show "nodejs/src/extension.ts")
            exported (re-exports source)
            direct (fn [pattern] (set (map (comp symbol second) (re-seq pattern source))))]
        (match! (set values)
                (into (:values exported) (direct #"(?m)^export async function (\w+)")))
        (match! (into (set types) (get type-exports additional-type-family))
                (into (:types exported) (direct #"(?m)^export (?:type|interface) (\w+)"))))
      (let [{:keys [export source blob]} (:events other-entrypoints)]
        (is (str/includes? index export))
        (is (= blob (str/trim (git "rev-parse" (str pin ":" source))))))
      (doseq [[owner fields] option-fields]
        (testing (str owner)
          (match! (set (mapcat val fields)) (direct-fields types owner 4))))
      (let [rpc (show "nodejs/src/generated/rpc.ts")]
        (doseq [[owner members] (:types (some :capability-override gaps))]
          (testing (str owner)
            (match! (set members) (direct-fields rpc owner 2)))))
      (doseq [[owner file] {'CopilotClient "nodejs/src/client.ts" 'CopilotSession "nodejs/src/session.ts"}]
        (testing (str owner)
          (match! (set (for [[member [class]] (get methods owner) :when (not= class :internal)] member))
                  (public-members (show file) owner)))))))
