(ns vis-spel.install
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [vis-spel.native :as native]
            [vis-spel.state :as state :refer [fail sql]])
  (:import [java.io FileOutputStream]
           [java.security MessageDigest]))

(def ^:private minimum [0 9 33])

(def ^:private max-binary (* 256 1024 1024))

(def ^:private api "https://api.github.com/repos/Blockether/spel/releases")

(def ^:private repo "https://github.com/Blockether/spel/releases")

(defn- request [url headers]
  (http/get url {:headers (assoc headers "User-Agent" "vis-spel") :as :stream
                 :client (http/client {:follow-redirects :normal})
                 :timeout 30000}))

(defn- metadata [suffix]
  (let [{:keys [body headers]} (request (str api suffix) {"Accept" "application/vnd.github+json"})
        max-size (* 1024 1024)]
    (with-open [stream body]
      (let [data (.readNBytes stream (inc max-size))]
        (when (> (count data) max-size) (fail "Release metadata exceeds 1 MiB"))
        [(json/parse-string-strict (String. data "UTF-8") true) (get headers "link" "")]))))

(defn- stable? [{:keys [tag_name draft prerelease]}]
  (and (string? tag_name) (re-matches #"v[0-9]+\.[0-9]+\.[0-9]+" tag_name)
    (not draft) (not prerelease) (native/version-at-least? (subs tag_name 1) minimum)))

(defn releases [{:keys [page per-page] :or {page 1 per-page 30}}]
  (when-not (and (integer? page) (pos? page)) (fail "page must be a positive integer"))
  (when-not (and (integer? per-page) (<= 1 per-page 100))
    (fail "per_page must be an integer between 1 and 100"))
  (let [[payload link] (metadata (str "?per_page=" per-page "&page=" page))]
    (when-not (and (vector? payload) (every? map? payload)) (fail "GitHub returned invalid release metadata"))
    {:releases (into [] (comp (filter stable?) (map (fn [{:keys [tag_name published_at]}]
                                                      {:version (subs tag_name 1) :url (str repo "/tag/" tag_name)
                                                       :published-at published_at}))) payload)
     :page page :next-page (when (str/includes? (str link) "rel=\"next\"") (inc page))}))

(defn- asset-name []
  (let [os (System/getProperty "os.name") machine (System/getProperty "os.arch")
        arch ({"x86_64" :amd64 "amd64" :amd64 "aarch64" :arm64 "arm64" :arm64} (str/lower-case machine))
        platform (cond (str/starts-with? os "Mac") :macos (str/starts-with? os "Windows") :windows
                   (= os "Linux") :linux)]
    (or ({[:linux :amd64] "spel-linux-amd64" [:linux :arm64] "spel-linux-arm64"
          [:macos :arm64] "spel-macos-arm64" [:windows :amd64] "spel-windows-amd64.exe"} [platform arch])
      (fail (str "No official Spel binary for " os "/" machine)))))

(defn- digest-hex [digest]
  (apply str (map #(format "%02x" (bit-and % 255)) (.digest digest))))

(defn- stream-digest [input output size]
  (let [digest (MessageDigest/getInstance "SHA-256") buffer (byte-array (* 1024 1024))
        deadline (+ (System/nanoTime) (* 180 1000000000))]
    (loop [total 0]
      (let [n (.read input buffer)]
        (if (neg? n)
          [total (digest-hex digest)]
          (let [total (+ total n)]
            (when (or (> total size) (> (System/nanoTime) deadline))
              (fail "Release download exceeded its size or time limit"))
            (.update digest buffer 0 n)
            (when output (.write output buffer 0 n))
            (recur total)))))))

(defn- download [version]
  (when-not (and (string? version) (re-matches #"[0-9]+\.[0-9]+\.[0-9]+" version))
    (fail "version must be a stable version such as 0.9.33"))
  (when-not (native/version-at-least? version minimum)
    (fail "Spel 0.9.33 or newer is required; the browser bridge is not supported"))
  (let [name (asset-name) tag (str "v" version) [release] (metadata (str "/tags/" tag))
        official (str repo "/download/" tag "/" name)
        {:keys [digest size browser_download_url]} (some #(when (= name (:name %)) %) (:assets release))]
    (when-not (and (map? release) (= tag (:tag_name release)) (stable? release))
      (fail "GitHub did not return the requested stable release"))
    (when-not (and (string? digest) (re-matches #"sha256:[0-9a-f]{64}" digest))
      (fail "Release asset has no SHA-256 digest; installation refused"))
    (when-not (= official browser_download_url)
      (fail "Release asset URL does not match the official release"))
    (when-not (and (integer? size) (<= 1 size max-binary)) (fail "Release asset size is invalid"))
    (let [path (fs/path state/*home* "bin" version name) expected (subs digest 7)]
      (state/private-dir! (fs/parent path))
      (if (fs/regular-file? path)
        (with-open [input (io/input-stream (fs/file path))]
          (when-not (= expected (second (stream-digest input nil max-binary)))
            (fail "Existing managed binary has a different SHA-256; remove it explicitly before reinstalling")))
        (let [temp (fs/create-temp-file {:dir (fs/parent path)})]
          (try
            (with-open [body (:body (request official {}))
                        output (FileOutputStream. (fs/file temp))]
              (when-not (= [size expected] (stream-digest body output size))
                (fail "Release download failed SHA-256 or size verification"))
              (.flush output)
              (.force (.getChannel output) true))
            (when-not (fs/windows?) (fs/set-posix-file-permissions temp "rwxr-xr-x"))
            (fs/move temp path {:atomic-move true :replace-existing true})
            (finally (fs/delete-if-exists temp)))))
      (str path))))

(defn install [{:keys [version browsers] :or {version "0.9.59" browsers true}}]
  (let [binary (download version) [code out] (native/execute binary ["version"] {})]
    (when (or (not (zero? code)) (not= (str "spel " version) (str/trim out)))
      (fail (str "Downloaded executable did not report Spel " version ". Check (spel/releases {}) for a supported release.")))
    (when browsers
      (let [[code out err] (native/execute binary ["install"] {:timeout 900})]
        (when-not (zero? code)
          (fail (str "Playwright browser installation failed (exit " code "). Check the setup error before retrying: " (if (empty? err) out err))))))
    (state/query (sql (str "INSERT INTO installation VALUES (1, %s, %s, %s) ON CONFLICT(singleton) DO UPDATE SET "
                        "version=excluded.version, executable=excluded.executable, browsers=excluded.browsers;") version binary browsers))
    {:version version :executable binary :browsers-installed browsers}))

(defn chromium-installed? [binary]
  (let [[code out] (native/execute binary ["install" "--dry-run" "--only-shell" "chromium"] {})]
    (boolean
      (and (zero? code)
        (some (fn [[_ location]]
                (let [root (fs/path (str/trim location))]
                  (and (str/starts-with? (fs/file-name root) "chromium_headless_shell-")
                    (some #(and (fs/regular-file? %) (fs/executable? %))
                      (mapcat #(fs/glob root (str "*/" %))
                        ["headless_shell" "headless_shell.exe" "chrome-headless-shell" "chrome-headless-shell.exe"])))))
          (re-seq #"(?m)^\s*Install location:[ \t]*(.+)$" out))))))

(defn installation [check-cache?]
  (when-let [{:keys [version executable browsers]} (first (state/query "SELECT * FROM installation WHERE singleton=1;"))]
    (when (fs/regular-file? executable)
      {:version version :executable executable :browsers-installed (and (state/flag? browsers) (or (not check-cache?) (chromium-installed? executable)))})))

(defn installed [] (installation true))
