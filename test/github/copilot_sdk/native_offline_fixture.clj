(ns github.copilot-sdk.native-offline-fixture
  (:require [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [github.copilot-sdk.teardown :as teardown])
  (:import [com.sun.net.httpserver HttpExchange HttpHandler HttpServer]
           [java.io File]
           [java.net InetSocketAddress]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files Path]
           [java.nio.file.attribute FileAttribute]
           [java.util Properties]
           [java.util.concurrent CompletableFuture TimeUnit]))

(def prompt "Read the offline fixture.")
(def answer "Native turn complete.")

(defn runtime-version []
  (let [loader (clojure.lang.RT/baseLoader)
        classifiers ["darwin-arm64" "darwin-x64" "linux-arm64" "linux-x64"
                     "linuxmusl-arm64" "linuxmusl-x64" "win32-arm64" "win32-x64"]
        resources (keep #(.getResource loader (str "native/" % "/platform.properties")) classifiers)]
    (when-not (= 1 (count resources))
      (throw (ex-info "Expected exactly one native classifier" {:resources (count resources)})))
    (with-open [in (io/input-stream (first resources))]
      (.getProperty (doto (Properties.) (.load in)) "version"))))

(defn- completion-stream [deltas finish]
  (let [chunk (fn [delta finish]
                (str "data: "
                     (json/write-str {:id "fixture-1" :object "chat.completion.chunk"
                                      :created 1 :model "probe-deployment"
                                      :choices [{:index 0 :delta delta :finish_reason finish}]})
                     "\n\n"))]
    (.getBytes (str (apply str (map #(chunk % nil) deltas))
                    (chunk {} finish)
                    "data: [DONE]\n\n")
               StandardCharsets/UTF_8)))

(defn- merge-calls
  "Join streamed tool-call fragments that share an :index into one call."
  [deltas]
  (->> (mapcat :tool_calls deltas)
       (reduce (fn [calls {:keys [index function] :as call}]
                 (if-let [previous (get calls index)]
                   (assoc calls index (-> previous
                                          (update-in [:function :name] str (:name function))
                                          (update-in [:function :arguments] str (:arguments function))))
                   (assoc calls index call)))
               (sorted-map))
       vals
       vec))

(defn- completion-body
  "The same reply as completion-stream, for a request without streaming."
  [deltas finish]
  (let [content (apply str (keep :content deltas))
        calls (merge-calls deltas)]
    (.getBytes (json/write-str {:id "fixture-1" :object "chat.completion" :created 1 :model "probe-deployment"
                                :choices [{:index 0 :finish_reason finish
                                           :message (cond-> {:role "assistant" :content (not-empty content)}
                                                      (seq calls) (assoc :tool_calls calls))}]})
               StandardCharsets/UTF_8)))

(defn- model-handler [requests reply ^CompletableFuture failure]
  (reify HttpHandler
    (handle [_ exchange]
      (try
        (with-open [^HttpExchange exchange exchange]
          (let [method (.getRequestMethod exchange)
                path (.getPath (.getRequestURI exchange))]
            (when-not (= [method path] ["POST" "/v1/chat/completions"])
              (throw (ex-info "Unexpected model endpoint" {:method method :path path})))
            (when (.containsKey (.getRequestHeaders exchange) "Authorization")
              (throw (ex-info "Offline model received an Authorization header" {})))
            (let [request (json/read (io/reader (.getRequestBody exchange) :encoding "UTF-8")
                                     :key-fn keyword)
                  history (swap! requests conj request)
                  [deltas finish] (reply history)
                  [content-type ^bytes response] (if (:stream request)
                                                   ["text/event-stream" (completion-stream deltas finish)]
                                                   ["application/json" (completion-body deltas finish)])]
              (.set (.getResponseHeaders exchange) "Content-Type" content-type)
              (.sendResponseHeaders exchange 200 (alength response))
              (.write (.getResponseBody exchange) response))))
        (catch Throwable error
          (.completeExceptionally failure error))))))

(defn- darwin-network-guard [port]
  (when (= "Mac OS X" (System/getProperty "os.name"))
    ;; The model is in the parent JVM. The SDK needs neither a listener nor a child process.
    ["/usr/bin/sandbox-exec" "-p"
     (str "(version 1)(allow default)(deny process-fork)(deny network*)"
          "(allow network-outbound (remote ip \"localhost:" port "\"))")]))

(defn- echo-lines!
  "Print the application's output as it arrives and keep its lines."
  [^Process process]
  (let [lines (atom [])
        out *out*
        thread (Thread. ^Runnable
                (fn []
                  (binding [*out* out]
                    (with-open [reader (io/reader (.getInputStream process) :encoding "UTF-8")]
                      (doseq [line (line-seq reader)]
                        (swap! lines conj line)
                        (println line))))))]
    (.setDaemon thread true)
    (.start thread)
    [thread lines]))

(defn- run-application! [^Path home port main-args stdin ^CompletableFuture failure]
  (let [classpath (->> (str/split (System/getProperty "java.class.path")
                                  (re-pattern (java.util.regex.Pattern/quote File/pathSeparator)))
                       (map #(.getAbsolutePath (io/file %)))
                       (str/join File/pathSeparator))
        command (concat (darwin-network-guard port)
                        [(str (io/file (System/getProperty "java.home") "bin" "java"))
                         "--enable-native-access=ALL-UNNAMED" (str "-Duser.home=" home)
                         (str "-Djava.io.tmpdir=" home) "-Dclojure.main.report=stderr"
                         "-cp" classpath "clojure.main"]
                        main-args [(str "http://127.0.0.1:" port "/v1") prompt])
        builder (doto (ProcessBuilder. ^java.util.List (vec command))
                  (.directory (.toFile home))
                  (.redirectError java.lang.ProcessBuilder$Redirect/INHERIT))]
    (doto (.environment builder)
      (.clear)
      (.putAll (merge (select-keys (into {} (System/getenv)) ["SystemRoot"])
                      {"HOME" (str home) "USERPROFILE" (str home) "TMPDIR" (str home)
                       "TEMP" (str home) "TMP" (str home)
                       "PATH" (str (.resolve home "no-programs"))})))
    (let [process (.start builder)
          [reader lines] (echo-lines! process)
          result (.toFile (.resolve home "result.edn"))]
      (teardown/with-cleanup
        #(when (.isAlive process)
           (.destroyForcibly process)
           (when-not (.waitFor process 5 TimeUnit/SECONDS)
             (throw (ex-info "Offline application did not stop" {}))))
        (with-open [in (.getOutputStream process)]
          (.write in (.getBytes (str stdin) StandardCharsets/UTF_8)))
        (.get (CompletableFuture/anyOf
               (into-array CompletableFuture [failure (.onExit process)]))
              90 TimeUnit/SECONDS)
        (when-not (zero? (.exitValue process))
          (throw (ex-info "Offline application failed" {:exit (.exitValue process)})))
        (.join ^Thread reader 5000)
        {:event (when (.isFile result) (edn/read-string (slurp result)))
         :output @lines}))))

(defn exercise-turn!
  "Run an application with an empty home. The model maps requests so far to
  [deltas finish-reason]. Return the application's result.edn as :event, its
  standard output lines as :output, and the model requests. Optional :stdin
  is the complete standard input; otherwise the application reads EOF."
  ([main-args reply] (exercise-turn! main-args reply {}))
  ([main-args reply {:keys [stdin]}]
   (let [home (Files/createTempDirectory "copilot-native-turn-" (make-array FileAttribute 0))]
     (teardown/with-cleanup
       #(with-open [paths (Files/walk home (make-array java.nio.file.FileVisitOption 0))]
          (doseq [path (reverse (iterator-seq (.iterator paths)))]
            (Files/delete path)))
       (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
             requests (atom [])
             failure (CompletableFuture.)]
         (teardown/with-cleanup #(.stop server 0)
           (.createContext server "/" (model-handler requests reply failure))
           (.start server)
           (assoc (run-application! home (.getPort (.getAddress server)) main-args stdin failure)
                  :requests @requests)))))))
