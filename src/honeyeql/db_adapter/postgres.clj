(ns ^:no-doc honeyeql.db-adapter.postgres
  (:require [clojure.string :as string]
            [next.jdbc.quoted :as quoted]
            [honey.sql :as hsql]
            [honeyeql.db-adapter.core :as db]
            [honeyeql.dsl :as dsl]
            [honeyeql.meta-data :as heql-md]
            [next.jdbc.sql :as jdbc])
  (:import [java.sql Connection DatabaseMetaData]
           [java.time LocalDateTime]
           [java.time.format DateTimeFormatter DateTimeFormatterBuilder]
           [java.time.temporal ChronoField]))

(hsql/register-fn! :ilike
                   (fn [_ [field value]]
                     (str (hsql/sql-kw field) " ILIKE "
                          (hsql/sql-kw value))))

(defn- format-left-join-lateral [_ args]
  (let [formatted-joins
        (mapv
         (fn [[join-group alias]]
           (let [[sql & params] (hsql/format join-group {:quoted true})]
             (into
              [(format "LEFT JOIN LATERAL (%s) AS \"%s\" ON TRUE"
                       sql
                       (name alias))]
              params)))
         args)]
    (into
     [(string/join " " (map first formatted-joins))]
     (mapcat rest formatted-joins))))

(hsql/register-clause! :honeyeql.pg/left-join-lateral
                       format-left-join-lateral
                       :right-join)

(hsql/register-fn! :honeyeql.pg/coalesce-array
                   (fn [_ [x]]
                     (let [[sql & args] (hsql/format x {:quoted true})]
                       (into [(str " COALESCE ((" sql "),'[]')")] args))))

(defmethod heql-md/get-db-config "PostgreSQL" [_]
  {:schema             {:default "public"
                        :ignore  #{"information_schema" "pg_catalog" "pg_toast"}}
   :foreign-key-suffix "_id"})

; Ref: https://www.postgresql.org/docs/current/datatype.html
(defn- pg-type->col-type [type-name]
  (case type-name
    ("bigint" "int8" "bigserial" "serial8") :attr.type/long
    ("bit" "bit varying")  :attr.type/string
    ("boolean" "bool")     :attr.type/boolean
    ("character" "char" "character varying" "varchar" "citext" "bpchar" "text" "money") :attr.type/string
    ("real" "float4" "float8") :attr.type/float
    "double precision" :attr.type/double
    ("numeric" "decimal") :attr.type/decimal
    "inet" :attr.type/ip-address
    ("integer" "int" "int2" "int4") :attr.type/integer
    "interval" :attr.type/time-span
    ("json" "jsonb") :attr.type/json
    ("macaddr" "macaddr8") :attr.type/string
    ("smallint" "smallserial" "serial" "serial2" "serial4") :attr.type/integer
    ; https://jdbc.postgresql.org/documentation/head/8-date-time.html
    "date" :attr.type/date
    ("time" "time without time zone") :attr.type/time
    ("timetz" "time with time zone") :attr.type/time-with-time-zone
    ("timestamp" "timestamp without time zone") :attr.type/date-time
    ("timestamptz" "timestamp with time zone") :attr.type/date-time-with-time-zone
    "uuid" :attr.type/uuid
    "xml" :attr.type/xml
    :attr.type/unknown))

(defmethod heql-md/derive-attr-type "PostgreSQL" [_ column-meta-data]
  (pg-type->col-type (:type_name column-meta-data)))

(defn- entities-meta-data [db-spec ^DatabaseMetaData jdbc-meta-data]
  (->> (into-array String ["TABLE" "VIEW" "MATERIALIZED VIEW"])
       (.getTables jdbc-meta-data nil "%" nil)
       (heql-md/datafied-result-set db-spec)
       vec))

(defn- attributes-meta-data [db-spec ^DatabaseMetaData jdbc-meta-data]
  (->> (.getColumns jdbc-meta-data nil "%" "%" nil)
       (heql-md/datafied-result-set db-spec)
       (remove (fn [{:keys [table_schem]}]
                 (or (= table_schem "information_schema")
                     (= table_schem "pg_catalog"))))
       vec))

(defn- primary-keys-meta-data [db-spec ^DatabaseMetaData jdbc-meta-data]
  (->> (.getPrimaryKeys jdbc-meta-data nil nil nil)
       (heql-md/datafied-result-set db-spec)
       vec))

(defn- foreign-keys-meta-data [db-spec ^DatabaseMetaData jdbc-meta-data]
  (->> (.getImportedKeys jdbc-meta-data nil nil nil)
       (heql-md/datafied-result-set db-spec)
       vec))

(defn- unique-keys-meta-data [db-spec ^DatabaseMetaData jdbc-meta-data entities]
  (mapcat (fn [{:keys [table_schem table_name]}]
            (->> (.getIndexInfo jdbc-meta-data nil table_schem table_name true false)
                (heql-md/datafied-result-set db-spec)
                 (filter
                  #(and
                    (:index_name %)
                    (:column_name %)
                    (nil? (:filter_condition %))))
                vec))
          entities))

(defmethod heql-md/get-db-meta-data "PostgreSQL" [_ db-spec ^Connection db-conn]
  (let [jdbc-meta-data  (.getMetaData db-conn)
        entities     (entities-meta-data db-spec jdbc-meta-data)]
    {:entities entities
     :attributes   (attributes-meta-data db-spec jdbc-meta-data)
     :primary-keys (primary-keys-meta-data db-spec jdbc-meta-data)
     :foreign-keys (foreign-keys-meta-data db-spec jdbc-meta-data)
     :unique-keys (unique-keys-meta-data db-spec jdbc-meta-data entities)}))

(defn- result-set-hql [hql]
  {:with   [[:rs hql]]
   :from   [[{:select [:*]
              :from   [:rs]} :rs]]
   :select [[[:raw "coalesce (json_agg(\"rs\"), '[]')::character varying as result"]]]})

(defn- hsql-raw-column-name [attr-md parent]
  (->> (heql-md/attr-column-name attr-md)
       (str parent ".")
       keyword))

(defn- hsql-column-name [heql-meta-data {:keys [alias function-attribute-ident function-args-attribute-ident key] :as n} attr-md]
  (let [{:keys [parent]} alias
        args-as-column (reduce (fn [m a]
                                 (let [c (if (vector? a) (second a) a)]
                                   (if (heql-md/attribute? heql-meta-data c)
                                     (assoc m c (hsql-raw-column-name (heql-md/attr-meta-data heql-meta-data c) parent))
                                     m)))
                               {}
                               function-args-attribute-ident)]
    (if function-attribute-ident
      (let [[sqlfn & args] (if (dsl/alias-expression? key)
                             (first key)
                             key)]
        (apply (partial vector sqlfn)
               (map (fn [arg]
                      (or
                       (args-as-column arg)
                       (when (vector? arg)
                         (apply vector (map #(or (args-as-column %) %) arg)))
                       arg))
                    args)))
      (hsql-raw-column-name attr-md parent))))

(defn- eql-node->select-expr [db-adapter heql-meta-data {:keys [attr-ident alias]
                                                         :as   eql-node}]
  (let [{:keys [parent self]} alias
        attr-md               (heql-md/attr-meta-data heql-meta-data (if (dsl/alias-expression? attr-ident)
                                                                       (first attr-ident)
                                                                       attr-ident))
        select-attr-expr      (case (:attr.column.ref/type attr-md)
                                :attr.column.ref.type/one-to-one (keyword (str parent "__" self))
                                (:attr.column.ref.type/one-to-many :attr.column.ref.type/many-to-many) (dsl/eql->hsql db-adapter heql-meta-data eql-node)
                                (hsql-column-name heql-meta-data eql-node attr-md))]
    [select-attr-expr (dsl/select-clause-alias eql-node)]))

(defn- assoc-one-to-one-hsql-queries [db-adapter heql-meta-data hsql eql-nodes]
  (if-let [one-to-one-join-children
           (seq (filter #(= :one-to-one-join (dsl/find-join-type heql-meta-data %)) eql-nodes))]
    (assoc hsql :honeyeql.pg/left-join-lateral (map #(dsl/eql->hsql db-adapter heql-meta-data %) one-to-one-join-children))
    hsql))

(defn- json-agg [select-alias]
  [[:json_agg (keyword (str (name select-alias) ".*"))]])

(def ^:private date-time-formatter
  (-> (DateTimeFormatterBuilder.)
      (.append DateTimeFormatter/ISO_LOCAL_DATE_TIME)
      (.appendFraction ChronoField/MICRO_OF_SECOND 0 6 true)
      .toFormatter))

(defrecord PostgresAdapter [db-spec heql-config heql-meta-data]
  db/DbAdapter
  (to-sql [pg-adapter hsql]
    (hsql/format (result-set-hql hsql) {:quoted true}))
  (query [pg-adapter sql]
    (-> (jdbc/query (:db-spec pg-adapter) sql)
        first
        :result))
  (coerce [_ value target-type]
    (case target-type
      :attr.type/date-time (LocalDateTime/parse value date-time-formatter)
      :attr.type/boolean value))
  (resolve-one-to-one-relationship-alias [_ {:keys [parent self]}]
    (keyword (format "%s__%s" parent self)))
  (select-clause [db-adapter heql-meta-data eql-nodes]
    (vec (map #(eql-node->select-expr db-adapter heql-meta-data %) eql-nodes)))
  (resolve-children-one-to-one-relationships [db-adapter heql-meta-data hsql eql-nodes]
    (assoc-one-to-one-hsql-queries db-adapter heql-meta-data hsql eql-nodes))
  (resolve-one-to-one-relationship [db-adapter heql-meta-data hsql {:keys [alias children]}]
    [(assoc-one-to-one-hsql-queries db-adapter heql-meta-data hsql children)
     (keyword (str (:parent alias) "__" (:self alias)))])
  (resolve-one-to-many-relationship [db-adapter heql-meta-data hsql {:keys [children]}]
    (let [projection-alias (gensym)]
      [[:honeyeql.pg/coalesce-array {:select [(json-agg projection-alias)]
                                     :from   [[(assoc-one-to-one-hsql-queries db-adapter heql-meta-data hsql children)
                                               projection-alias]]}]]))
  (resolve-many-to-many-relationship [db-adapter heql-meta-data hsql {:keys [children]}]
    (let [projection-alias (gensym)]
      [[:honeyeql.pg/coalesce-array {:select [(json-agg projection-alias)]
                                     :from   [[(assoc-one-to-one-hsql-queries db-adapter heql-meta-data hsql children)
                                               projection-alias]]}]]))
  (column-fn [db-adapter]
    quoted/ansi)
  (table-fn [db-adapter]
    (fn [table-name]
      (->> (string/split table-name #"\.")
           (map #(format "\"%s\"" %))
           (string/join ".")))))
