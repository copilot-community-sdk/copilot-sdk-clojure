(ns session-filesystem
  "Store session state in a filesystem that the application provides. The
  first client writes a timeline entry; a second client reads it back. No
  model turn is needed, so no account is needed."
  (:require [clojure.string :as str]
            [copilot.sdk :as copilot]
            [copilot.sdk.tool-set :as tool-set])
  (:import [java.nio.charset StandardCharsets]
           [java.time Instant]))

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

(def store (memory-provider (atom {"/" nil})))

;; Without :base-directory, the SDK gives the runtime a private temporary home.
(def client-options
  {:mode :empty :session-fs {:initial-cwd "/" :session-state-path "/session" :conventions "posix"}})

;; tool-set/isolated allows only built-in tools that do no host I/O.
(def session-options
  {:tools {:available-tools tool-set/isolated}
   :state {:create-session-fs-provider store}})

(defn -main []
  (let [message "Stored in the application's session filesystem."
        id (copilot/with-client [client client-options]
             (copilot/with-session [session client (assoc session-options :name "Filesystem example")]
               (copilot/await!! (copilot/log! session message))
               (copilot/session-id session)))]
    (println "Wrote a timeline entry for session" id)
    (println "Journal in the store:" ((:exists store) "/session/events.jsonl"))
    (copilot/with-client [client client-options]
      (copilot/with-resumed-session [session client id session-options]
        (doseq [event (copilot/await!! (copilot/history session))
                :when (= :copilot/session.info (:type event))]
          (println "Read from a new client:" (get-in event [:data :message])))))))
