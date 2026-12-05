package main

import (
	"database/sql"
	"flag"
	"log"
	"net/http"
	"os"
	"strings"
	"time"

	"github.com/go-sql-driver/mysql"
)

func main() {
	healthcheck := flag.Bool("healthcheck", false, "check the local readiness endpoint and exit")
	flag.Parse()
	if *healthcheck {
		client := http.Client{Timeout: 4 * time.Second}
		response, err := client.Get("http://127.0.0.1:8080/readyz")
		if err != nil {
			os.Exit(1)
		}
		response.Body.Close()
		if response.StatusCode != http.StatusOK {
			os.Exit(1)
		}
		return
	}

	address, passwordFile := os.Getenv("MYSQL_ADDR"), os.Getenv("MYSQL_PASSWORD_FILE")
	if address == "" || passwordFile == "" {
		log.Fatal("MYSQL_ADDR and MYSQL_PASSWORD_FILE are required")
	}
	secret, err := os.ReadFile(passwordFile)
	if err != nil || len(strings.TrimSpace(string(secret))) == 0 {
		log.Fatal("could not read the API database password file")
	}
	cfg := mysql.NewConfig()
	cfg.User, cfg.Passwd = "telemetry_api", strings.TrimSpace(string(secret))
	cfg.Net, cfg.Addr, cfg.DBName = "tcp", address, "telemetry"
	cfg.ParseTime, cfg.Loc = true, time.UTC
	// MySQL's generated certificate is self-signed. The database is on the project network.
	cfg.TLSConfig = "skip-verify"
	cfg.Timeout = 5 * time.Second
	connector, err := mysql.NewConnector(cfg)
	if err != nil {
		log.Fatal("could not configure MySQL connectivity")
	}
	db := sql.OpenDB(connector)
	defer db.Close()
	db.SetMaxOpenConns(8)
	db.SetMaxIdleConns(4)
	db.SetConnMaxLifetime(5 * time.Minute)

	api := measurementAPI{db: db}
	mux := http.NewServeMux()
	mux.HandleFunc("/readyz", api.ready)
	mux.HandleFunc("/measurements", api.measurements)
	mux.HandleFunc("/measurements/batch", api.measurementBatch)
	server := http.Server{
		Addr: ":8080", Handler: mux, ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout: 10 * time.Second, WriteTimeout: 125 * time.Second, IdleTimeout: 60 * time.Second,
	}
	log.Print("measurements API listening on port 8080")
	log.Fatal(server.ListenAndServe())
}
