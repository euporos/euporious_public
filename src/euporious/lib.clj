(ns euporious.lib
  "Small helpers Biff 1 used to provide and Biff 2 has no equivalent for
  (ported from com.biffweb at cbc0be3)."
  (:require [reitit.ring :as reitit-ring]
            [ring.middleware.anti-forgery :as anti-forgery]
            [rum.core :as rum]))

(defn render
  "Rum hiccup -> HTML response."
  [body]
  {:status 200
   :headers {"content-type" "text/html; charset=utf-8"}
   :body (str "<!DOCTYPE html>\n" (rum/render-static-markup body))})

(defn wrap-render-rum
  "Handlers may return a Rum vector instead of a response map."
  [handler]
  (fn [ctx]
    (let [response (handler ctx)]
      (if (vector? response)
        {:status 200
         :headers {"content-type" "text/html"}
         :body (str "<!DOCTYPE html>\n" (rum/render-static-markup response))}
        response))))

(defn wrap-https-scheme
  "nginx terminates TLS and talks plain HTTP to the app, so with
  :biff.ring/secure (the default; false in dev) every request counts as https.
  Without this, absolute redirects and the per-site base URL would say http."
  [handler]
  (fn [{:keys [biff.ring/secure] :or {secure true} :as ctx}]
    (handler (if (and secure (= :http (:scheme ctx)))
               (assoc ctx :scheme :https)
               ctx))))

(defn- default-on-error [{:keys [status]}]
  {:status status
   :headers {"content-type" "text/html"}
   :body (str "<h1>" (get {404 "Not Found" 405 "Method Not Allowed" 406 "Not Acceptable"}
                          status "Error")
              "</h1>")})

(defn reitit-handler
  "Ring handler for `routes` with trailing-slash redirects. 404/405/406 go to
  `on-error`, else to the request's :biff.ring/on-error, with :status set."
  [{:keys [routes on-error]}]
  (let [error-handler (fn [status]
                        (fn [ctx]
                          ((or on-error (:biff.ring/on-error ctx) default-on-error)
                           (assoc ctx :status status))))]
    (reitit-ring/ring-handler
     (reitit-ring/router routes)
     (reitit-ring/routes
      (reitit-ring/redirect-trailing-slash-handler)
      (reitit-ring/create-default-handler
       {:not-found          (error-handler 404)
        :method-not-allowed (error-handler 405)
        :not-acceptable     (error-handler 406)})))))

(defn form
  "POST form with the anti-forgery token (and any :hidden fields) included."
  [{:keys [hidden] :as opts} & body]
  [:form (-> (merge {:method "post"} opts)
             (dissoc :hidden)
             (assoc-in [:style :margin-bottom] 0))
   (for [[k v] (cond-> hidden
                 (bound? #'anti-forgery/*anti-forgery-token*)
                 (assoc "__anti-forgery-token" anti-forgery/*anti-forgery-token*))
         :when (some? v)]
     [:input {:type "hidden"
              :name (name k)
              :value v}])
   body])

(defn base-html
  [{:base/keys [title description lang image icon url canonical head]}
   & contents]
  [:html
   {:lang lang
    :style {:min-height "100%"
            :height "auto"}}
   [:head
    [:title title]
    [:meta {:name "description" :content description}]
    [:meta {:content title :property "og:title"}]
    [:meta {:content description :property "og:description"}]
    (when image
      [:<>
       [:meta {:content image :property "og:image"}]
       [:meta {:content "summary_large_image" :name "twitter:card"}]])
    (when-some [url (or url canonical)]
      [:meta {:content url :property "og:url"}])
    (when-some [url (or canonical url)]
      [:link {:ref "canonical" :href url}])
    [:meta {:name "viewport" :content "width=device-width, initial-scale=1"}]
    (when icon
      [:link {:rel "icon"
              :type "image/png"
              :sizes "16x16"
              :href icon}])
    [:meta {:charset "utf-8"}]
    (into [:<>] head)]
   [:body
    {:style {:position "absolute"
             :width "100%"
             :min-height "100%"
             :display "flex"
             :flex-direction "column"}}
    contents]])
