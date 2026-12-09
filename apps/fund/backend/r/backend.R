# Mode B R quantitative fund worker speaking protocol "cloview-bridge/1" over UTF-8 stdio.
#
# Implements:
#   - "fund/analyze"    exact 8-step zero-lookahead signal pipeline + [zoom_start..zoom_end] KPIs
#   - "fund/fetch"      live CN (Eastmoney pingzhongdata/lsjz, DayFund, 1234567 fundgz) &
#                       Global (Yahoo Finance v8 query1/query2, Stooq) HTTP crawlers
#   - "fund/import-csv" flexible CSV import (date,nav / FSRQ,DWJZ / Date,Close; YYYY-MM-DD & YYYY/MM/DD)
#   - "fund/export-csv" 2-col NAV and 12-col signal table UTF-8 CSV export
#   - "plot/render"     "fund_nav", "fund_pct", "fund_vol" 2x ragg/png + R grid graphics with
#                       aligned [left=68, right=width-20] epoch-day date coordmaps
#   - "widget/render"   "fund_3panel" 3-row shared-X interactive HTML widget with unified vertical
#                       spike crosshair & bidirectional zoom sync via window.cloview

if (!requireNamespace("jsonlite", quietly = TRUE)) {
  message("cloview R fund backend: jsonlite is required")
  quit(save = "no", status = 3)
}

PROTOCOL <- "cloview-bridge/1"
VERSION <- "0.1.0"
PLOTS <- c("fund_nav", "fund_pct", "fund_vol")
WIDGETS <- c("fund_3panel")

SIG_LOW <- intToUtf8(c(0x4F4E, 0x4F4D))    # 低位
SIG_HIGH <- intToUtf8(c(0x9AD8, 0x4F4D))   # 高位
SIG_WAIT <- intToUtf8(c(0x7B49, 0x5F85))   # 等待
MID_DOT <- intToUtf8(0x00B7)

if (!exists("%||%", envir = baseenv())) `%||%` <- function(a, b) if (is.null(a)) b else a
has_pkg <- function(pkg) requireNamespace(pkg, quietly = TRUE)

for (loc in c("C.UTF-8", "en_US.UTF-8", "UTF-8")) {
  if (isTRUE(l10n_info()[["UTF-8"]])) break
  invisible(suppressWarnings(Sys.setlocale("LC_CTYPE", loc)))
}

input <- file("stdin", open = "r")
output <- stdout()

read_message_line <- function() readLines(input, n = 1L, warn = FALSE, encoding = "UTF-8")

send <- function(msg) {
  line <- enc2utf8(as.character(jsonlite::toJSON(msg, auto_unbox = TRUE, null = "null", na = "null", digits = NA)))
  writeLines(line, con = output, useBytes = TRUE)
  flush(output)
}

result_msg <- function(id, res) list(jsonrpc = "2.0", id = id, result = res)
error_msg <- function(id, code, message, data = NULL) {
  err <- list(code = code, message = as.character(message))
  if (!is.null(data)) err$data <- data
  list(jsonrpc = "2.0", id = id, error = err)
}

write_utf8_lines <- function(path, lines) {
  dir.create(dirname(path), recursive = TRUE, showWarnings = FALSE)
  con <- base::file(path, open = "wb")
  on.exit(close(con), add = TRUE)
  writeLines(enc2utf8(as.character(lines)), con = con, useBytes = TRUE)
}

read_utf8_text <- function(path) {
  paste(readLines(path, warn = FALSE, encoding = "UTF-8"), collapse = "\n")
}

script_dir <- function() {
  a <- grep("^--file=", commandArgs(trailingOnly = FALSE), value = TRUE)
  if (length(a)) dirname(normalizePath(sub("^--file=", "", a[1L]), winslash = "/")) else getwd()
}

DEFAULT_WATCHLIST <- list(
  list(code = "110011", name = paste0("110011 ", MID_DOT, " CN Quality Growth Hybrid")),
  list(code = "510300", name = paste0("510300 ", MID_DOT, " CSI 300 Index ETF")),
  list(code = "VFIAX",  name = paste0("VFIAX ", MID_DOT, " Vanguard 500 Index Admiral (USD)"))
)

OUT_DIR <- Sys.getenv("CLOVIEW_FUND_OUT_DIR", file.path(tempdir(), "cloview-fund-r"))
dir.create(OUT_DIR, recursive = TRUE, showWarnings = FALSE)
OUT_DIR <- normalizePath(OUT_DIR, winslash = "/", mustWork = TRUE)

COUNTER <- 0L
RECENT_FILES <- list()
SIGNAL_CACHE <- new.env(hash = TRUE, parent = emptyenv())

forget_old_files <- function(stem, path) {
  files <- c(RECENT_FILES[[stem]], path)
  if (length(files) > 2L) {
    unlink(files[seq_len(length(files) - 2L)])
    files <- utils::tail(files, 2L)
  }
  RECENT_FILES[[stem]] <<- files
}

resolve_app_dir <- function() {
  env_d <- Sys.getenv("CLOVIEW_FUND_APP_DIR", "")
  here <- script_dir()
  cands <- c(if (nzchar(env_d)) env_d else character(),
             file.path(here, "..", ".."),
             getwd(),
             file.path(getwd(), "apps", "fund"))
  for (c in cands) {
    if (dir.exists(file.path(c, "data"))) {
      return(normalizePath(c, winslash = "/", mustWork = TRUE))
    }
  }
  normalizePath(file.path(here, "..", ".."), winslash = "/", mustWork = FALSE)
}

default_workspace_dir <- function() {
  raw <- Sys.getenv("CLOVIEW_FUND_WORKSPACE_DIR", "")
  if (!nzchar(raw)) raw <- file.path(Sys.getenv("USERPROFILE", Sys.getenv("HOME", tempdir())), ".cloview-fund", "funds")
  dir.create(raw, recursive = TRUE, showWarnings = FALSE)
  normalizePath(raw, winslash = "/", mustWork = TRUE)
}

ensure_workspace_seeded <- function(ws_override = NULL) {
  ws <- if (is.character(ws_override) && length(ws_override) == 1L && nzchar(trimws(ws_override))) {
    dir.create(trimws(ws_override), recursive = TRUE, showWarnings = FALSE)
    normalizePath(trimws(ws_override), winslash = "/", mustWork = TRUE)
  } else {
    default_workspace_dir()
  }
  data_dir <- file.path(resolve_app_dir(), "data")
  for (entry in DEFAULT_WATCHLIST) {
    src <- file.path(data_dir, paste0(entry$code, ".csv"))
    dst <- file.path(ws, paste0(entry$code, ".csv"))
    if (file.exists(src) && !file.exists(dst)) {
      file.copy(src, dst, overwrite = TRUE)
    }
  }
  wl_file <- file.path(ws, "watchlist.json")
  if (!file.exists(wl_file)) {
    write_utf8_lines(wl_file, as.character(jsonlite::toJSON(DEFAULT_WATCHLIST, auto_unbox = TRUE)))
  }
  ws
}

read_watchlist <- function(ws) {
  wl_file <- file.path(ws, "watchlist.json")
  stored <- if (file.exists(wl_file)) {
    tryCatch(jsonlite::fromJSON(read_utf8_text(wl_file), simplifyVector = FALSE), error = function(e) NULL)
  } else NULL
  base <- if (is.list(stored) && length(stored) > 0L) stored else DEFAULT_WATCHLIST
  known <- vapply(base, function(x) as.character(x$code %||% ""), character(1L))
  csvs <- sort(list.files(ws, pattern = "\\.[Cc][Ss][Vv]$", full.names = FALSE))
  for (fn in csvs) {
    code <- sub("\\.[Cc][Ss][Vv]$", "", fn)
    if (nzchar(code) && !(code %in% known)) {
      base[[length(base) + 1L]] <- list(code = code, name = code)
      known <- c(known, code)
    }
  }
  base
}

upsert_watchlist <- function(ws, code, fund_name = NULL) {
  cur <- read_watchlist(ws)
  c_str <- trimws(as.character(code))
  raw_nm <- trimws(as.character(fund_name %||% ""))
  nm <- if (nzchar(raw_nm)) {
    if (startsWith(raw_nm, c_str)) raw_nm else paste0(c_str, " ", MID_DOT, " ", raw_nm)
  } else c_str
  found <- FALSE
  for (i in seq_along(cur)) {
    if (identical(as.character(cur[[i]]$code), c_str)) {
      found <- TRUE
      if (nzchar(raw_nm) && !identical(raw_nm, c_str)) cur[[i]]$name <- nm
    }
  }
  if (!found) cur[[length(cur) + 1L]] <- list(code = c_str, name = nm)
  write_utf8_lines(file.path(ws, "watchlist.json"), as.character(jsonlite::toJSON(cur, auto_unbox = TRUE)))
  cur
}

resolve_fund_name <- function(ws, code, explicit_name = NULL) {
  s <- trimws(as.character(explicit_name %||% ""))
  if (nzchar(s)) return(s)
  for (it in read_watchlist(ws)) {
    if (identical(as.character(it$code), as.character(code))) return(as.character(it$name %||% code))
  }
  as.character(code)
}

resolve_csv_file <- function(params) {
  explicit <- params$csv_path
  if (is.character(explicit) && length(explicit) == 1L && nzchar(trimws(explicit)) && file.exists(trimws(explicit))) {
    return(normalizePath(trimws(explicit), winslash = "/", mustWork = TRUE))
  }
  ws <- ensure_workspace_seeded(params$workspace_dir)
  code <- trimws(as.character(params$fund_code %||% params$code %||% "110011"))
  if (!nzchar(code)) code <- "110011"
  file.path(ws, paste0(code, ".csv"))
}

# ---------------------------------------------------------------------------
# Date helpers, CSV codecs & Crawler wire parsers

detect_date_token <- function(raw) {
  if (!is.character(raw) || length(raw) != 1L || is.na(raw)) return(NULL)
  s <- trimws(raw)
  m <- regmatches(s, regexec("^([0-9]{4})([-/.])([0-9]{1,2})([-/.])([0-9]{1,2})(\\b|\\s|T|$)", s))[[1L]]
  if (length(m) < 6L || !identical(m[3L], m[5L])) return(NULL)
  iso <- sprintf("%04d-%02d-%02d", as.integer(m[2L]), as.integer(m[4L]), as.integer(m[6L]))
  dt <- tryCatch(as.Date(iso, format = "%Y-%m-%d"), error = function(e) NA)
  if (is.na(dt) || !identical(format(dt, "%Y-%m-%d"), iso)) return(NULL)
  list(iso = iso, sep = if (identical(m[3L], "/")) "/" else "-")
}

normalize_date_str <- function(raw) {
  tok <- detect_date_token(as.character(raw %||% ""))
  if (is.null(tok)) NULL else tok$iso
}

parse_num_safe <- function(x) {
  if (is.null(x) || length(x) != 1L || is.logical(x)) return(NA_real_)
  v <- suppressWarnings(as.numeric(trimws(as.character(x))))
  if (length(v) == 1L && is.finite(v)) v else NA_real_
}

merge_nav_df <- function(dates, navs) {
  if (length(dates) == 0L || length(navs) == 0L) {
    return(data.frame(date = character(), nav = numeric(), stringsAsFactors = FALSE))
  }
  n <- min(length(dates), length(navs))
  iso <- character(n)
  val <- numeric(n)
  keep <- logical(n)
  for (i in seq_len(n)) {
    d <- normalize_date_str(dates[i])
    v <- parse_num_safe(navs[i])
    if (!is.null(d) && is.finite(v) && v > 0) {
      iso[i] <- d
      val[i] <- v
      keep[i] <- TRUE
    }
  }
  if (!any(keep)) {
    return(data.frame(date = character(), nav = numeric(), stringsAsFactors = FALSE))
  }
  df <- data.frame(date = iso[keep], nav = val[keep], stringsAsFactors = FALSE)
  # keep last occurrence on duplicate date, then sort ascending
  df <- df[!duplicated(df$date, fromLast = TRUE), , drop = FALSE]
  df[order(df$date), , drop = FALSE]
}

parse_flexible_nav_csv_with_sep <- function(csv_text) {
  txt <- sub("^\ufeff", "", as.character(csv_text %||% ""))
  lines <- unlist(strsplit(txt, "\r?\n"))
  lines <- lines[nzchar(trimws(lines))]
  if (length(lines) == 0L) {
    return(list(df = data.frame(date = character(), nav = numeric(), stringsAsFactors = FALSE), last_sep = "-"))
  }
  mat <- tryCatch(utils::read.csv(text = paste(lines, collapse = "\n"), header = FALSE,
                                  stringsAsFactors = FALSE, colClasses = "character"),
                  error = function(e) NULL)
  if (is.null(mat) || nrow(mat) == 0L || ncol(mat) < 2L) {
    return(list(df = data.frame(date = character(), nav = numeric(), stringsAsFactors = FALSE), last_sep = "-"))
  }
  first_tok <- detect_date_token(mat[1L, 1L])
  if (is.null(first_tok)) {
    hdr <- tolower(trimws(as.character(mat[1L, ])))
    d_cands <- c("date", "fsrq", "jzrq", "nav_date", "trading_date")
    n_cands <- c("nav", "dwjz", "close", "adj close", "adj_close", "unit_nav", "value")
    d_idx <- which(hdr %in% d_cands)[1L]; if (is.na(d_idx)) d_idx <- 1L
    n_idx <- which(hdr %in% n_cands)[1L]; if (is.na(n_idx)) n_idx <- 2L
    mat <- mat[-1L, , drop = FALSE]
  } else {
    d_idx <- 1L; n_idx <- 2L
  }
  if (nrow(mat) == 0L) {
    return(list(df = data.frame(date = character(), nav = numeric(), stringsAsFactors = FALSE), last_sep = "-"))
  }
  isos <- character(); seps <- character(); navs <- numeric()
  for (i in seq_len(nrow(mat))) {
    tok <- detect_date_token(mat[i, d_idx])
    nv <- parse_num_safe(mat[i, n_idx])
    if (!is.null(tok) && is.finite(nv) && nv > 0) {
      isos <- c(isos, tok$iso)
      seps <- c(seps, tok$sep)
      navs <- c(navs, nv)
    }
  }
  if (length(isos) == 0L) {
    return(list(df = data.frame(date = character(), nav = numeric(), stringsAsFactors = FALSE), last_sep = "-"))
  }
  best_i <- which.max(as.numeric(as.Date(isos)))
  list(df = merge_nav_df(isos, navs), last_sep = seps[best_i])
}

parse_flexible_nav_csv <- function(csv_text) {
  parse_flexible_nav_csv_with_sep(csv_text)$df
}

next_date_from_csv <- function(csv_text) {
  res <- parse_flexible_nav_csv_with_sep(csv_text)
  if (nrow(res$df) == 0L) return(NULL)
  max_iso <- tail(res$df$date, 1L)
  nxt_iso <- format(as.Date(max_iso) + 1L, "%Y-%m-%d")
  if (identical(res$last_sep, "/")) gsub("-", "/", nxt_iso, fixed = TRUE) else nxt_iso
}

format_nav_csv_lines <- function(df, decimals = 4L) {
  fmt <- paste0("%.", as.integer(decimals), "f")
  c("date,nav", sprintf(paste0("%s,", fmt), df$date, df$nav))
}

format_signals_csv_lines <- function(sig_df) {
  hdr <- "date,nav,ret,cumW,p,ema_s,ema_l,vol,raw_sig,low_run,high_run,signal_final"
  fnum <- function(v, dec) {
    ifelse(is.na(v) | !is.finite(v), "", sprintf(paste0("%.", dec, "f"), v))
  }
  rows <- paste(
    sig_df$date,
    fnum(sig_df$nav, 4L),
    fnum(sig_df$ret, 6L),
    fnum(sig_df$cumW, 6L),
    fnum(sig_df$p, 6L),
    fnum(sig_df$ema_s, 6L),
    fnum(sig_df$ema_l, 6L),
    fnum(sig_df$vol, 6L),
    sig_df$raw_sig,
    as.integer(sig_df$low_run),
    as.integer(sig_df$high_run),
    sig_df$signal_final,
    sep = ","
  )
  c(hdr, rows)
}

# ---------------------------------------------------------------------------
# Live HTTP Crawlers (CN & Global)

BROWSER_UA <- "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

http_get_text <- function(url, headers = character()) {
  if (has_pkg("curl")) {
    h <- curl::new_handle(timeout = 8, connecttimeout = 8, followlocation = TRUE, useragent = BROWSER_UA)
    if (length(headers) > 0L) curl::handle_setheaders(h, .list = as.list(headers))
    res <- curl::curl_fetch_memory(url, handle = h)
    if (res$status_code < 200L || res$status_code >= 300L) {
      stop(sprintf("HTTP %d from %s", res$status_code, url))
    }
    txt <- rawToChar(res$content)
    Encoding(txt) <- "UTF-8"
    return(txt)
  }
  tf <- tempfile("cloview-http-")
  on.exit(unlink(tf), add = TRUE)
  old_to <- getOption("timeout")
  options(timeout = 8)
  on.exit(options(timeout = old_to), add = TRUE)
  utils::download.file(url, tf, mode = "wb", quiet = TRUE, headers = c(`User-Agent` = BROWSER_UA, headers))
  read_utf8_text(tf)
}

is_cn_code <- function(code) grepl("^[0-9]{6}$", trimws(as.character(code %||% "")))

stooq_symbol <- function(sym) {
  s <- tolower(trimws(as.character(sym %||% "")))
  if (endsWith(s, ".l")) paste0(substr(s, 1L, nchar(s) - 2L), ".uk")
  else if (grepl("\\.", s)) s
  else paste0(s, ".us")
}

filter_df_range <- function(df, start_iso, end_iso) {
  if (nrow(df) == 0L) return(df)
  keep <- rep(TRUE, nrow(df))
  if (!is.null(start_iso) && nzchar(start_iso)) keep <- keep & (df$date >= start_iso)
  if (!is.null(end_iso) && nzchar(end_iso)) keep <- keep & (df$date <= end_iso)
  df[keep, , drop = FALSE]
}

fetch_eastmoney_pingzhong <- function(code, start_iso, end_iso) {
  ms <- sprintf("%.0f", as.numeric(Sys.time()) * 1000)
  url <- sprintf("https://fund.eastmoney.com/pingzhongdata/%s.js?v=%s", utils::URLencode(code, reserved = TRUE), ms)
  body <- http_get_text(url, c(Referer = "https://fund.eastmoney.com/"))
  nm_m <- regmatches(body, regexec('fS_name\\s*=\\s*"([^"]*)"', body))[[1L]]
  fname <- if (length(nm_m) >= 2L && nzchar(trimws(nm_m[2L]))) trimws(nm_m[2L]) else NULL
  arr_m <- regmatches(body, regexec("Data_netWorthTrend\\s*=\\s*(\\[[\\s\\S]*?\\])\\s*;", body, perl = TRUE))[[1L]]
  if (length(arr_m) < 2L) return(NULL)
  items <- jsonlite::fromJSON(arr_m[2L], simplifyVector = FALSE)
  xs <- numeric(); ys <- numeric()
  for (it in items) {
    if (is.list(it) && is.numeric(it$x) && !is.null(it$y)) {
      yv <- parse_num_safe(it$y)
      if (is.finite(yv) && yv > 0) {
        xs <- c(xs, as.numeric(it$x))
        ys <- c(ys, yv)
      }
    }
  }
  if (length(xs) == 0L) return(NULL)
  days <- floor((xs + 28800000) / 86400000)
  dates <- format(as.Date(days, origin = "1970-01-01"), "%Y-%m-%d")
  df <- filter_df_range(merge_nav_df(dates, ys), start_iso, end_iso)
  if (nrow(df) == 0L) return(NULL)
  list(name = fname, df = df, source = "cn-eastmoney-pingzhongdata")
}

fetch_eastmoney_lsjz <- function(code, start_iso, end_iso) {
  s_arg <- start_iso %||% ""
  e_arg <- end_iso %||% ""
  all_d <- character(); all_v <- numeric()
  page <- 1L
  while (page <= 40L) {
    ms <- sprintf("%.0f", as.numeric(Sys.time()) * 1000)
    url <- sprintf(
      "https://api.fund.eastmoney.com/f10/lsjz?callback=undefined&fundCode=%s&pageIndex=%d&pageSize=200&startDate=%s&endDate=%s&_=%s",
      utils::URLencode(code, reserved = TRUE), page,
      utils::URLencode(s_arg, reserved = TRUE), utils::URLencode(e_arg, reserved = TRUE), ms
    )
    hdrs <- c(Referer = "https://fundf10.eastmoney.com/",
              Cookie = sprintf("st_asi=delete; nid_create_time=%s; gvi_create_time=%s", ms, ms))
    raw <- trimws(http_get_text(url, hdrs))
    inner <- sub("^[A-Za-z0-9_$.]+\\s*\\(([\\s\\S]*)\\)\\s*;?\\s*$", "\\1", raw, perl = TRUE)
    doc <- jsonlite::fromJSON(inner, simplifyVector = FALSE)
    lsjz <- doc$Data$LSJZList %||% list()
    if (length(lsjz) == 0L) break
    for (it in lsjz) {
      all_d <- c(all_d, as.character(it$FSRQ %||% ""))
      all_v <- c(all_v, parse_num_safe(it$DWJZ))
    }
    tot <- as.integer(doc$TotalCount %||% length(lsjz))
    if (tot <= page * 200L) break
    page <- page + 1L
  }
  df <- filter_df_range(merge_nav_df(all_d, all_v), start_iso, end_iso)
  if (nrow(df) == 0L) return(NULL)
  list(name = NULL, df = df, source = "cn-eastmoney-lsjz")
}

fetch_dayfund <- function(code, start_iso, end_iso) {
  url <- sprintf("https://m.dayfund.cn/ajs/ajaxdata.shtml?showtype=getfundvalue&fundcode=%s",
                 utils::URLencode(code, reserved = TRUE))
  lines <- unlist(strsplit(http_get_text(url, c(Referer = "https://m.dayfund.cn/")), "\r?\n"))
  ds <- character(); vs <- numeric()
  for (ln in lines) {
    if (grepl("|", ln, fixed = TRUE)) {
      pts <- strsplit(trimws(ln), "|", fixed = TRUE)[[1L]]
      if (length(pts) >= 2L) {
        ds <- c(ds, pts[1L]); vs <- c(vs, parse_num_safe(pts[2L]))
      }
    }
  }
  df <- filter_df_range(merge_nav_df(ds, vs), start_iso, end_iso)
  if (nrow(df) == 0L) return(NULL)
  list(name = NULL, df = df, source = "cn-dayfund")
}

fetch_tiantian_intraday <- function(code) {
  tryCatch({
    ms <- sprintf("%.0f", as.numeric(Sys.time()) * 1000)
    url <- sprintf("https://fundgz.1234567.com.cn/js/%s.js?rt=%s", utils::URLencode(code, reserved = TRUE), ms)
    s <- trimws(http_get_text(url, c(Referer = "https://fund.eastmoney.com/")))
    m <- regmatches(s, regexec("^jsonpgz\\(\\s*(\\{[\\s\\S]*\\})\\s*\\);?$", s, perl = TRUE))[[1L]]
    if (length(m) < 2L) return(NULL)
    obj <- jsonlite::fromJSON(m[2L], simplifyVector = FALSE)
    gsz <- parse_num_safe(obj$gsz)
    gzdate <- normalize_date_str(obj$gztime %||% obj$jzrq %||% "")
    if (is.finite(gsz) && gsz > 0 && !is.null(gzdate)) {
      list(name = trimws(as.character(obj$name %||% "")), gsz = gsz, gzdate = gzdate)
    } else NULL
  }, error = function(e) NULL)
}

fetch_yahoo_v8 <- function(code, start_iso, end_iso) {
  now_sec <- floor(as.numeric(Sys.time()))
  p1 <- if (!is.null(start_iso) && nzchar(start_iso)) as.numeric(as.Date(start_iso)) * 86400 - 86400 else now_sec - 1100 * 86400
  p2 <- if (!is.null(end_iso) && nzchar(end_iso)) as.numeric(as.Date(end_iso)) * 86400 + 86400 else now_sec + 86400
  last_err <- NULL
  for (host in c("query1.finance.yahoo.com", "query2.finance.yahoo.com")) {
    res <- tryCatch({
      url <- sprintf("https://%s/v8/finance/chart/%s?period1=%.0f&period2=%.0f&interval=1d",
                     host, utils::URLencode(code, reserved = TRUE), p1, p2)
      doc <- jsonlite::fromJSON(http_get_text(url, c(Accept = "application/json")), simplifyVector = FALSE)
      r0 <- doc$chart$result[[1L]]
      if (is.null(r0)) stop("empty yahoo chart result")
      meta <- r0$meta %||% list()
      nm <- trimws(as.character(meta$longName %||% meta$shortName %||% meta$symbol %||% code))
      gmt <- as.numeric(meta$gmtoffset %||% 0)
      ts_l <- r0$timestamp %||% list()
      cl_l <- r0$indicators$quote[[1L]]$close %||% list()
      m <- min(length(ts_l), length(cl_l))
      ds <- character(); vs <- numeric()
      for (i in seq_len(m)) {
        tv <- ts_l[[i]]; cv <- parse_num_safe(cl_l[[i]])
        if (is.numeric(tv) && is.finite(cv) && cv > 0) {
          days <- floor((as.numeric(tv) + gmt) / 86400)
          ds <- c(ds, format(as.Date(days, origin = "1970-01-01"), "%Y-%m-%d"))
          vs <- c(vs, cv)
        }
      }
      df <- filter_df_range(merge_nav_df(ds, vs), start_iso, end_iso)
      if (nrow(df) == 0L) stop("no yahoo rows in range")
      list(name = nm, df = df, source = sprintf("global-yahoo (%s)", host))
    }, error = function(e) { last_err <<- e; NULL })
    if (!is.null(res)) return(res)
  }
  if (!is.null(last_err)) stop(conditionMessage(last_err))
  NULL
}

fetch_stooq <- function(code, start_iso, end_iso) {
  sym <- stooq_symbol(code)
  d1 <- gsub("-", "", if (!is.null(start_iso) && nzchar(start_iso)) start_iso else "2023-01-01", fixed = TRUE)
  d2 <- gsub("-", "", if (!is.null(end_iso) && nzchar(end_iso)) end_iso else format(Sys.Date(), "%Y-%m-%d"), fixed = TRUE)
  url <- sprintf("https://stooq.com/q/d/l/?s=%s&d1=%s&d2=%s&i=d", utils::URLencode(sym, reserved = TRUE), d1, d2)
  body <- http_get_text(url)
  if (startsWith(tolower(trimws(body)), "no data")) return(NULL)
  df <- filter_df_range(parse_flexible_nav_csv(body), start_iso, end_iso)
  if (nrow(df) == 0L) return(NULL)
  list(name = code, df = df, source = "global-stooq")
}

crawl_fund <- function(code, source, start_iso, end_iso, incremental) {
  src <- tolower(trimws(as.character(source %||% "auto")))
  cn <- is_cn_code(code)
  fns <- if (identical(src, "cn-eastmoney")) {
    if (incremental) list(fetch_eastmoney_lsjz, fetch_eastmoney_pingzhong) else list(fetch_eastmoney_pingzhong, fetch_eastmoney_lsjz)
  } else if (identical(src, "cn-dayfund")) {
    list(fetch_dayfund, fetch_eastmoney_lsjz, fetch_eastmoney_pingzhong)
  } else if (identical(src, "global-yahoo")) {
    list(fetch_yahoo_v8)
  } else if (identical(src, "global-stooq")) {
    list(fetch_stooq, fetch_yahoo_v8)
  } else if (cn) {
    if (incremental) list(fetch_eastmoney_lsjz, fetch_eastmoney_pingzhong, fetch_dayfund)
    else list(fetch_eastmoney_pingzhong, fetch_eastmoney_lsjz, fetch_dayfund)
  } else {
    list(fetch_yahoo_v8, fetch_stooq)
  }
  errs <- character()
  for (fn in fns) {
    res <- tryCatch(fn(code, start_iso, end_iso), error = function(e) { errs <<- c(errs, conditionMessage(e)); NULL })
    if (!is.null(res) && nrow(res$df) > 0L) return(res)
  }
  stop(sprintf("All live data sources failed for '%s': %s", code, paste(errs, collapse = "; ")))
}

# ---------------------------------------------------------------------------
# Exact 8-Step Quantitative Signal Pipeline

clamp_int <- function(v, lo, hi, fallback) {
  d <- parse_num_safe(v)
  n <- if (is.finite(d)) as.integer(round(d)) else as.integer(fallback)
  max(as.integer(lo), min(as.integer(hi), n))
}

clamp_num <- function(v, lo, hi, fallback) {
  d <- parse_num_safe(v)
  val <- if (is.finite(d)) d else as.numeric(fallback)
  max(as.numeric(lo), min(as.numeric(hi), val))
}

normalize_params <- function(raw) {
  m <- if (is.list(raw)) raw else list()
  list(
    w = clamp_int(m$w, 5L, 60L, 20L),
    ema_s = clamp_int(m$ema_s, 5L, 60L, 20L),
    ema_l = clamp_int(m$ema_l, 20L, 180L, 60L),
    q_low = clamp_num(m$q_low, 0.05, 0.45, 0.20),
    q_high = clamp_num(m$q_high, 0.55, 0.95, 0.80),
    vol_mult = clamp_num(m$vol_mult, 0.5, 3.0, 1.2),
    m_confirm = clamp_int(m$m_confirm, 1L, 10L, 4L),
    hold_min = clamp_int(m$hold_min, 1L, 30L, 9L)
  )
}

prepare_nav_df <- function(df, opts) {
  base <- merge_nav_df(df$date, df$nav)
  est_on <- isTRUE(opts$append_estimate)
  est_v <- parse_num_safe(opts$estimate_nav)
  t_iso <- trimws(as.character(opts$today_iso %||% ""))
  if (!nzchar(t_iso)) t_iso <- format(as.Date(Sys.time(), tz = "UTC"), "%Y-%m-%d")
  if (est_on && is.finite(est_v) && est_v > 0 && nchar(t_iso) == 10L) {
    if (nrow(base) == 0L || tail(base$date, 1L) < t_iso) {
      base <- rbind(base, data.frame(date = t_iso, nav = est_v, stringsAsFactors = FALSE))
    }
  }
  base
}

compute_signals <- function(raw_df, raw_opts = list()) {
  params <- normalize_params(raw_opts)
  W <- params$w
  EMA_S <- params$ema_s
  EMA_L <- params$ema_l
  Q_LOW <- params$q_low
  Q_HIGH <- params$q_high
  VOL_MULT <- params$vol_mult
  M_CONFIRM <- params$m_confirm
  HOLD_MIN <- params$hold_min

  clean <- prepare_nav_df(raw_df, raw_opts)
  n <- nrow(clean)
  if (n == 0L) {
    return(list(df = data.frame(), vol_med = 0.0, vol_thresh = 0.0, params = params))
  }
  dates <- clean$date
  navs <- as.numeric(clean$nav)

  # Step 1: ret (ret[1] = NA; ret[i] = nav[i]/nav[i-1] - 1 for i >= 2)
  ret <- rep(NA_real_, n)
  if (n >= 2L) {
    ret[2L:n] <- navs[2L:n] / navs[1L:(n - 1L)] - 1.0
  }

  # Step 2: cumW (1-based index i >= W + 1 has W non-NA returns ret[(i-W+1):i])
  cumW <- rep(NA_real_, n)
  if (n >= (W + 1L)) {
    for (i in (W + 1L):n) {
      cumW[i] <- prod(1.0 + ret[(i - W + 1L):i]) - 1.0
    }
  }

  # Step 3: expanding percentile p (zero lookahead)
  p_vec <- rep(NA_real_, n)
  seen <- numeric(0L)
  for (i in seq_len(n)) {
    cw <- cumW[i]
    if (!is.na(cw)) {
      cnt <- sum(seen <= cw) + 1L
      tot <- length(seen) + 1L
      p_vec[i] <- cnt / tot
      seen <- c(seen, cw)
    }
  }

  # Step 4: EMAs (adjust = False)
  a_s <- 2.0 / (EMA_S + 1.0)
  a_l <- 2.0 / (EMA_L + 1.0)
  ema_s <- numeric(n); ema_l <- numeric(n)
  ema_s[1L] <- navs[1L]; ema_l[1L] <- navs[1L]
  if (n >= 2L) {
    for (i in 2L:n) {
      ema_s[i] <- a_s * navs[i] + (1.0 - a_s) * ema_s[i - 1L]
      ema_l[i] <- a_l * navs[i] + (1.0 - a_l) * ema_l[i - 1L]
    }
  }

  # Step 5: rolling W-day annualized sample volatility (stats::sd uses ddof = 1)
  ann <- sqrt(252.0)
  vol <- rep(NA_real_, n)
  if (n >= (W + 1L)) {
    for (i in (W + 1L):n) {
      vol[i] <- stats::sd(ret[(i - W + 1L):i]) * ann
    }
  }
  valid_vols <- vol[!is.na(vol) & is.finite(vol)]
  vol_med <- if (length(valid_vols) > 0L) as.numeric(stats::median(valid_vols)) else 0.0
  vol_thresh <- VOL_MULT * vol_med

  # Step 6: raw_sig
  raw_sig <- rep(SIG_WAIT, n)
  for (i in seq_len(n)) {
    if (!is.na(p_vec[i]) && !is.na(vol[i])) {
      if (p_vec[i] <= Q_LOW && ema_s[i] > ema_l[i] && vol[i] <= vol_thresh) {
        raw_sig[i] <- SIG_LOW
      } else if (p_vec[i] >= Q_HIGH && ema_s[i] < ema_l[i] && vol[i] <= vol_thresh) {
        raw_sig[i] <- SIG_HIGH
      }
    }
  }

  # Step 7: M_CONFIRM consecutive days
  low_run <- integer(n); high_run <- integer(n)
  signal <- rep(SIG_WAIT, n)
  for (i in seq_len(n)) {
    low_run[i] <- if (identical(raw_sig[i], SIG_LOW)) (if (i > 1L) low_run[i - 1L] + 1L else 1L) else 0L
    high_run[i] <- if (identical(raw_sig[i], SIG_HIGH)) (if (i > 1L) high_run[i - 1L] + 1L else 1L) else 0L
    if (low_run[i] >= M_CONFIRM) signal[i] <- SIG_LOW
    else if (high_run[i] >= M_CONFIRM) signal[i] <- SIG_HIGH
  }

  # Step 8: HOLD_MIN minimum holding lock
  last_s <- signal[1L]
  hold <- 1L
  final <- rep(SIG_WAIT, n)
  final[1L] <- last_s
  if (n >= 2L) {
    for (i in 2L:n) {
      if (!identical(signal[i], last_s)) {
        last_s <- signal[i]
        hold <- 1L
        final[i] <- last_s
      } else {
        hold <- hold + 1L
        final[i] <- last_s
      }
      if (hold < HOLD_MIN) {
        final[i] <- final[i - 1L]
      }
    }
  }

  out_df <- data.frame(
    date = dates, nav = navs, ret = ret, cumW = cumW, p = p_vec,
    ema_s = ema_s, ema_l = ema_l, vol = vol,
    raw_sig = raw_sig, low_run = low_run, high_run = high_run, signal_final = final,
    stringsAsFactors = FALSE
  )
  list(df = out_df, vol_med = vol_med, vol_thresh = vol_thresh, params = params)
}

signal_code <- function(sig) {
  s <- as.character(sig)
  ifelse(s == SIG_LOW | s == "LOW", "LOW", ifelse(s == SIG_HIGH | s == "HIGH", "HIGH", "WAIT"))
}

slice_window_df <- function(df, zoom_start, zoom_end) {
  if (nrow(df) == 0L) return(list(sliced = df, zoom_start = "", zoom_end = ""))
  full_start <- df$date[1L]; full_end <- tail(df$date, 1L)
  zs0 <- trimws(as.character(zoom_start %||% "")); if (!nzchar(zs0)) zs0 <- full_start
  ze0 <- trimws(as.character(zoom_end %||% "")); if (!nzchar(ze0)) ze0 <- full_end
  if (zs0 <= ze0) { zs <- zs0; ze <- ze0 } else { zs <- ze0; ze <- zs0 }
  sub_df <- df[df$date >= zs & df$date <= ze, , drop = FALSE]
  if (nrow(sub_df) == 0L) sub_df <- df
  list(sliced = sub_df, zoom_start = sub_df$date[1L], zoom_end = tail(sub_df$date, 1L))
}

load_and_compute_signals <- function(params) {
  csv_f <- resolve_csv_file(params)
  if (!file.exists(csv_f)) stop(paste("Fund CSV not found:", csv_f))
  mtime <- as.character(file.info(csv_f)$mtime)
  norm_p <- normalize_params(params)
  t_iso <- trimws(as.character(params$today_iso %||% ""))
  if (!nzchar(t_iso)) t_iso <- format(as.Date(Sys.time(), tz = "UTC"), "%Y-%m-%d")
  ckey <- paste(csv_f, mtime, paste(unlist(norm_p), collapse = ":"),
                isTRUE(params$append_estimate), parse_num_safe(params$estimate_nav), t_iso, sep = "|")
  if (exists(ckey, envir = SIGNAL_CACHE, inherits = FALSE)) {
    return(get(ckey, envir = SIGNAL_CACHE, inherits = FALSE))
  }
  raw_df <- parse_flexible_nav_csv(read_utf8_text(csv_f))
  opts <- params
  opts$today_iso <- t_iso
  comp <- compute_signals(raw_df, opts)
  comp$raw_df <- raw_df
  comp$csv_file <- csv_f
  if (length(ls(envir = SIGNAL_CACHE)) > 16L) rm(list = ls(envir = SIGNAL_CACHE), envir = SIGNAL_CACHE)
  assign(ckey, comp, envir = SIGNAL_CACHE)
  comp
}

# ---------------------------------------------------------------------------
# Tier 1: 2x PNG + Aligned [left=68, right=width-20] R Grid Renderer & Coordmap

opt_str <- function(options, k, fallback) {
  v <- options[[k]]
  if (is.character(v) && length(v) == 1L && !is.na(v) && nzchar(trimws(v))) trimws(v) else fallback
}

theme_tokens <- function(options) {
  dark <- identical(as.character(options$theme %||% "light"), "dark")
  list(
    dark = dark,
    bg = opt_str(options, "bg", if (dark) "#0D1117" else "#FFFFFF"),
    fg = opt_str(options, "fg", if (dark) "#E6EDF3" else "#1F2328"),
    muted = opt_str(options, "muted", if (dark) "#8B949E" else "#57606A"),
    grid = opt_str(options, "grid", if (dark) "#21262D" else "#EAEEF2"),
    border = opt_str(options, "border", if (dark) "#30363D" else "#D0D7DE"),
    accent = opt_str(options, "accent", if (dark) "#58A6FF" else "#0969DA"),
    nav = if (dark) "#E6EDF3" else "#0F172A",
    ema_s = if (dark) "#58A6FF" else "#2563EB",
    ema_l = if (dark) "#F59E0B" else "#D97706",
    low = if (dark) "#3FB950" else "#16A34A",
    high = if (dark) "#F85149" else "#DC2626",
    pct = if (dark) "#A371F7" else "#7C3AED",
    vol = if (dark) "#F59E0B" else "#B45309"
  )
}

nice_step <- function(span, target_ticks = 4L) {
  s <- if (span > 0) span else 1.0
  raw <- s / max(2L, target_ticks)
  mag <- 10 ^ floor(log10(raw))
  norm <- raw / mag
  mult <- if (norm <= 1.5) 1.0 else if (norm <= 3.0) 2.0 else if (norm <= 7.0) 5.0 else 10.0
  mult * mag
}

continuous_y_axis <- function(raw_min, raw_max, zero_floor = FALSE) {
  lo0 <- if (zero_floor) min(0.0, raw_min) else raw_min
  hi0 <- if ((raw_max - lo0) <= 1e-9) lo0 + 1.0 else raw_max
  span <- hi0 - lo0
  step <- nice_step(span, 4L)
  d0 <- if (zero_floor && lo0 >= 0.0) 0.0 else step * floor((lo0 - 0.05 * span) / step)
  d1 <- step * ceiling((hi0 + 0.07 * span) / step)
  if (d1 <= d0) d1 <- d0 + step
  fspan <- d1 - d0
  dec <- if (fspan >= 100.0) 0L else if (fspan >= 10.0) 1L else if (fspan >= 1.0) 2L else 3L
  fmt <- paste0("%.", dec, "f")
  vals <- seq(d0, d1 + 1e-9 * step, by = step)
  ticks <- lapply(vals, function(v) {
    cl <- if (abs(v) < 1e-9 * step) 0.0 else v
    list(pos = round(cl, 6), label = sprintf(fmt, cl))
  })
  list(domain = c(d0, d1), ticks = ticks)
}

open_png_device <- function(path, width, height, scale, bg) {
  px_w <- as.integer(round(width * scale))
  px_h <- as.integer(round(height * scale))
  if (has_pkg("ragg")) {
    ragg::agg_png(path, width = px_w, height = px_h, units = "px", res = 96 * scale, background = bg)
  } else {
    grDevices::png(path, width = px_w, height = px_h, units = "px", res = 96 * scale, bg = bg)
  }
  c(px_w, px_h)
}

render_fund_plot <- function(path, plot_name, options, width, height, scale) {
  comp <- load_and_compute_signals(options)
  win <- slice_window_df(comp$df, options$zoom_start, options$zoom_end)
  sliced <- win$sliced
  if (nrow(sliced) == 0L) stop("No fund rows available to plot")
  params <- comp$params
  vol_thresh <- comp$vol_thresh
  tok <- theme_tokens(options)

  left <- 68.0
  right <- as.numeric(width) - 20.0
  top <- 26.0
  bottom <- as.numeric(height) - 26.0

  days <- as.integer(as.numeric(as.Date(sliced$date)))
  d_min <- days[1L]; d_max <- tail(days, 1L)
  if (d_min == d_max) { x0 <- d_min - 0.5; x1 <- d_max + 0.5 } else { x0 <- as.numeric(d_min); x1 <- as.numeric(d_max) }

  m <- nrow(sliced)
  tc <- min(6L, m)
  t_idxs <- if (m <= 1L) 1L else unique(as.integer(round(seq(1, m, length.out = tc))))
  x_ticks <- lapply(t_idxs, function(idx) list(pos = days[idx], label = sliced$date[idx]))

  if (identical(plot_name, "fund_nav")) {
    all_y <- c(sliced$nav, sliced$ema_s, sliced$ema_l)
    ys <- continuous_y_axis(min(all_y, na.rm = TRUE), max(all_y, na.rm = TRUE), FALSE)
    def_title <- sprintf("NAV + EMA%d/EMA%d + Confirmed LOW/HIGH Signals", params$ema_s, params$ema_l)
    y_col <- "nav"
  } else if (identical(plot_name, "fund_pct")) {
    ys <- list(domain = c(0.0, 1.0),
               ticks = list(list(pos = 0.0, label = "0.00"), list(pos = 0.2, label = "0.20"),
                            list(pos = 0.5, label = "0.50"), list(pos = 0.8, label = "0.80"),
                            list(pos = 1.0, label = "1.00")))
    def_title <- sprintf("cum%d Expanding Percentile (p) [Q_LOW=%.2f, Q_HIGH=%.2f]", params$w, params$q_low, params$q_high)
    y_col <- "p"
  } else {
    vs <- c(sliced$vol[!is.na(sliced$vol)], vol_thresh, 0.02)
    ys <- continuous_y_axis(0.0, max(vs), TRUE)
    def_title <- sprintf("Rolling %dd Annualized Volatility [vol_thresh=%.3f]", params$w, vol_thresh)
    y_col <- "vol"
  }
  y0 <- ys$domain[1L]; y1 <- ys$domain[2L]
  y_ticks <- ys$ticks

  map_x <- function(xv) if (abs(x1 - x0) <= 1e-9) left else left + ((xv - x0) / (x1 - x0)) * (right - left)
  map_y <- function(yv) if (abs(y1 - y0) <= 1e-9) bottom else bottom - ((yv - y0) / (y1 - y0)) * (bottom - top)
  nx <- function(px) px / width
  ny <- function(py) 1.0 - (py / height)

  px_dims <- open_png_device(path, width, height, scale, tok$bg)
  tryCatch({
    grid::grid.newpage()
    grid::grid.rect(gp = grid::gpar(fill = tok$bg, col = NA))
    ttl <- opt_str(options, "title", def_title)
    grid::grid.text(ttl, x = nx(left), y = ny(13), just = c("left", "center"),
                    gp = grid::gpar(col = tok$fg, fontsize = 10.5, fontface = "bold"))

    for (tk in y_ticks) {
      py <- map_y(tk$pos)
      if (py >= (top - 0.5) && py <= (bottom + 0.5)) {
        grid::grid.lines(x = nx(c(left, right)), y = ny(c(py, py)), gp = grid::gpar(col = tok$grid, lwd = 1))
        grid::grid.text(tk$label, x = nx(left - 6), y = ny(py), just = c("right", "center"),
                        gp = grid::gpar(col = tok$muted, fontsize = 8.8))
      }
    }
    for (i in seq_along(x_ticks)) {
      tk <- x_ticks[[i]]
      px <- map_x(tk$pos)
      grid::grid.lines(x = nx(c(px, px)), y = ny(c(top, bottom)), gp = grid::gpar(col = tok$grid, lwd = 1))
      hj <- if (i == 1L) "left" else if (i == length(x_ticks)) "right" else "center"
      grid::grid.text(tk$label, x = nx(px), y = ny(bottom + 12), just = c(hj, "center"),
                      gp = grid::gpar(col = tok$muted, fontsize = 8.8))
    }
    grid::grid.lines(x = nx(c(left, right)), y = ny(c(bottom, bottom)), gp = grid::gpar(col = tok$border, lwd = 1))
    grid::grid.lines(x = nx(c(left, left)), y = ny(c(top, bottom)), gp = grid::gpar(col = tok$border, lwd = 1))

    draw_series <- function(vals, col, lwd) {
      ok <- which(!is.na(vals) & is.finite(vals))
      if (length(ok) >= 2L) {
        grid::grid.lines(x = nx(map_x(days[ok])), y = ny(map_y(vals[ok])),
                         gp = grid::gpar(col = col, lwd = lwd, lineend = "round", linejoin = "round"))
      }
    }

    if (identical(plot_name, "fund_nav")) {
      draw_series(sliced$ema_l, tok$ema_l, 1.4)
      draw_series(sliced$ema_s, tok$ema_s, 1.5)
      draw_series(sliced$nav, tok$nav, 1.9)
      for (idx in seq_len(m)) {
        sf <- sliced$signal_final[idx]
        if (identical(sf, SIG_LOW)) {
          cx <- map_x(days[idx]); cy <- map_y(sliced$nav[idx]) + 5.0
          grid::grid.polygon(x = nx(c(cx, cx - 4.2, cx + 4.2)), y = ny(c(cy - 4.5, cy + 3.8, cy + 3.8)),
                             gp = grid::gpar(fill = tok$low, col = NA))
        } else if (identical(sf, SIG_HIGH)) {
          cx <- map_x(days[idx]); cy <- map_y(sliced$nav[idx]) - 5.0
          grid::grid.polygon(x = nx(c(cx, cx - 4.2, cx + 4.2)), y = ny(c(cy + 4.5, cy - 3.8, cy - 3.8)),
                             gp = grid::gpar(fill = tok$high, col = NA))
        }
      }
    } else if (identical(plot_name, "fund_pct")) {
      py_l <- map_y(params$q_low); py_h <- map_y(params$q_high)
      grid::grid.lines(x = nx(c(left, right)), y = ny(c(py_l, py_l)), gp = grid::gpar(col = tok$low, lwd = 1.2, lty = "dashed"))
      grid::grid.lines(x = nx(c(left, right)), y = ny(c(py_h, py_h)), gp = grid::gpar(col = tok$high, lwd = 1.2, lty = "dashed"))
      draw_series(sliced$p, tok$pct, 1.7)
    } else {
      py_v <- map_y(vol_thresh)
      if (py_v >= top && py_v <= bottom) {
        grid::grid.lines(x = nx(c(left, right)), y = ny(c(py_v, py_v)), gp = grid::gpar(col = tok$high, lwd = 1.2, lty = "dashed"))
      }
      draw_series(sliced$vol, tok$vol, 1.7)
    }
  }, finally = grDevices::dev.off())

  picked <- if (m <= 300L) seq_len(m) else sort(unique(c(1L, m, as.integer(round(seq(1, m, length.out = 280L))), which(sliced$signal_final != SIG_WAIT))))
  y_vec <- sliced[[y_col]]
  items <- list()
  for (idx in picked) {
    yv <- y_vec[idx]
    if (!is.na(yv) && is.finite(yv)) {
      k <- length(items) + 1L
      items[[k]] <- list(index = k, kind = "point", x = days[idx], y = as.numeric(yv),
                         px = map_x(days[idx]), py = map_y(yv), label = sliced$date[idx])
    }
  }
  coordmap <- list(
    width = as.integer(round(width)),
    height = as.integer(round(height)),
    panels = list(list(
      panel = 1L,
      bbox = list(left = left, right = right, top = top, bottom = bottom),
      domain = list(x = I(as.numeric(c(x0, x1))), y = I(as.numeric(c(y0, y1)))),
      axes = list(x = list(kind = "date", ticks = x_ticks),
                  y = list(kind = "continuous", ticks = y_ticks)),
      items = items
    ))
  )
  list(width_px = px_dims[1L], height_px = px_dims[2L], coordmap = coordmap)
}

# ---------------------------------------------------------------------------
# Tier 2: 3-Row Shared-X Interactive HTML Widget (`fund_3panel`)

render_3panel_widget_html <- function(options, width, height) {
  comp <- load_and_compute_signals(options)
  df <- comp$df
  if (nrow(df) == 0L) stop("No fund rows available for fund_3panel widget")
  win <- slice_window_df(df, options$zoom_start, options$zoom_end)
  params <- comp$params
  tok <- theme_tokens(options)
  flabel <- as.character(options$fund_name %||% options$fund_code %||% "Fund")
  title <- paste0(flabel, " - 3-Panel Shared-X Synced Signal Explorer")
  cfg <- list(
    source = "r",
    title = title,
    heights = I(c(0.55, 0.22, 0.23)),
    zoom_start = win$zoom_start,
    zoom_end = win$zoom_end,
    q_low = params$q_low,
    q_high = params$q_high,
    vol_thresh = comp$vol_thresh,
    ema_s_span = params$ema_s,
    ema_l_span = params$ema_l,
    w_span = params$w,
    dates = I(as.character(df$date)),
    nav = I(as.numeric(df$nav)),
    ema_s = I(as.numeric(df$ema_s)),
    ema_l = I(as.numeric(df$ema_l)),
    p = I(df$p),
    vol = I(df$vol),
    sig = I(as.character(signal_code(df$signal_final))),
    theme = list(bg = tok$bg, fg = tok$fg, muted = tok$muted, grid = tok$grid, border = tok$border,
                 accent = tok$accent, nav = tok$nav, ema_s = tok$ema_s, ema_l = tok$ema_l,
                 low = tok$low, high = tok$high, pct = tok$pct, vol = tok$vol)
  )
  cfg_json <- as.character(jsonlite::toJSON(cfg, auto_unbox = TRUE, null = "null", na = "null", digits = NA))
  c(
    "<!DOCTYPE html>",
    "<html lang=\"en\"><head><meta charset=\"utf-8\">",
    sprintf("<style>html,body{margin:0;padding:0;width:100%%;height:100%%;overflow:hidden;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif;background:%s;color:%s;user-select:none;}#wrap{display:flex;flex-direction:column;width:100%%;height:100%%;box-sizing:border-box;padding:6px 10px;}#bar{display:flex;align-items:center;justify-content:space-between;gap:8px;margin-bottom:4px;font-size:11.5px;flex-wrap:wrap;}.ttl{font-weight:700;font-size:12.5px;}#readout{font-family:ui-monospace,Consolas,monospace;font-size:11px;color:%s;}.ctrls{display:flex;align-items:center;gap:6px;}.pill{padding:2px 8px;border-radius:999px;font-size:10.5px;font-weight:600;border:1px solid %s;color:%s;}button.rst{cursor:pointer;padding:2px 9px;border-radius:5px;font-size:11px;font-weight:600;border:1px solid %s;background:transparent;color:%s;}#stage{position:relative;flex:1;min-height:260px;}svg{width:100%%;height:100%%;display:block;cursor:crosshair;}</style>",
            tok$bg, tok$fg, tok$muted, tok$border, tok$muted, tok$border, tok$fg),
    "<script id=\"cloview-widget-bridge\">(function(){var w=window,q=w.__cloviewQueue=w.__cloviewQueue||[],c=w.cloview=w.cloview||{};c._listeners=Array.isArray(c._listeners)?c._listeners:[];if(typeof c.postMessage!=='function'){c.postMessage=function(p){var j=JSON.stringify(p===undefined?null:p);if(w.__cloviewHost&&typeof w.__cloviewHost.postMessage==='function'){w.__cloviewHost.postMessage(j);}else if(w.chrome&&w.chrome.webview&&typeof w.chrome.webview.postMessage==='function'){w.chrome.webview.postMessage(j);}else{q.push(j);}};}if(typeof c.onHostData!=='function'){c.onHostData=function(fn){if(typeof fn==='function'){c._listeners.push(fn);if(c.hostData!==undefined){try{fn(c.hostData);}catch(e){}}}};}if(typeof c._deliverHostData!=='function'){c._deliverHostData=function(d){c.hostData=d;var ls=c._listeners?c._listeners.slice():[];for(var i=0;i<ls.length;i++){try{ls[i](d);}catch(e){}}};}})();</script>",
    "</head><body>",
    "<div id=\"wrap\"><div id=\"bar\"><span class=\"ttl\" id=\"w-title\"></span><span id=\"readout\">Hover any panel for unified 3-row crosshair readout; drag X-range to zoom all 3 panels</span><div class=\"ctrls\"><span class=\"pill\" id=\"range-pill\"></span><span class=\"pill\">R 3-Panel Shared-X</span><button class=\"rst\" id=\"reset-btn\" type=\"button\">Reset All</button></div></div><div id=\"stage\"><svg id=\"svg\" xmlns=\"http://www.w3.org/2000/svg\"></svg></div></div>",
    "<script>",
    paste0("(function(){var CFG=", cfg_json, ";"),
    "var dates=CFG.dates||[],n=dates.length,T=CFG.theme||{};var zStart=CFG.zoom_start||dates[0],zEnd=CFG.zoom_end||dates[n-1];var hoverIdx=null,dragX0=null,dragX1=null,geom=null;var svg=document.getElementById('svg'),vlineEl=null,readout=document.getElementById('readout'),rangePill=document.getElementById('range-pill');document.getElementById('w-title').textContent=CFG.title;window.__hostZoomSeq=0;",
    "function mk(tag,a){var e=document.createElementNS('http://www.w3.org/2000/svg',tag);for(var k in a)e.setAttribute(k,String(a[k]));return e;}",
    "function sliceIndices(){var i0=0,i1=n-1;while(i0<n-1&&dates[i0]<zStart)i0++;while(i1>i0&&dates[i1]>zEnd)i1--;if(i1<=i0){i0=0;i1=n-1;}return [i0,i1];}",
    "function setVLine(px,idx){if(!vlineEl||!geom)return;if(px===null||idx===null){vlineEl.setAttribute('display','none');return;}vlineEl.setAttribute('x1',String(px));vlineEl.setAttribute('x2',String(px));vlineEl.setAttribute('y1',String(geom.top));vlineEl.setAttribute('y2',String(geom.bottom));vlineEl.setAttribute('display','inline');var pv=CFG.p[idx],vv=CFG.vol[idx];readout.textContent=dates[idx]+' | NAV '+Number(CFG.nav[idx]).toFixed(4)+' | EMA'+CFG.ema_s_span+' '+Number(CFG.ema_s[idx]).toFixed(4)+' | EMA'+CFG.ema_l_span+' '+Number(CFG.ema_l[idx]).toFixed(4)+' | p '+(pv==null?'--':Number(pv).toFixed(3))+' | Vol '+(vv==null?'--':Number(vv).toFixed(3))+' | '+CFG.sig[idx];}",
    sprintf("function draw(){var r=svg.getBoundingClientRect();var W=Math.max(380,r.width||%d),H=Math.max(260,r.height||%d);while(svg.firstChild)svg.removeChild(svg.firstChild);if(!n)return;", as.integer(width), max(260L, as.integer(height) - 36L)),
    "var ij=sliceIndices(),i0=ij[0],i1=ij[1],cnt=Math.max(1,i1-i0);window.__zoomRange=[dates[i0],dates[i1]];rangePill.textContent=dates[i0]+' .. '+dates[i1]+' ('+(i1-i0+1)+'d)';var left=68,right=W-20,topPad=10,botPad=24,gap=14;var availH=H-topPad-botPad-2*gap;var h1=availH*0.55,h2=availH*0.22,h3=availH*0.23;var p1={t:topPad,b:topPad+h1},p2={t:p1.b+gap,b:p1.b+gap+h2},p3={t:p2.b+gap,b:p2.b+gap+h3};geom={left:left,right:right,top:p1.t,bottom:p3.b,i0:i0,i1:i1,panels:[p1,p2,p3]};",
    "function mx(i){return left+((i-i0)/cnt)*(right-left);}",
    "function drawPanelFrame(pn,yMin,yMax,ticks,title){svg.appendChild(mk('rect',{x:left,y:pn.t,width:right-left,height:pn.b-pn.t,fill:'none',stroke:T.border}));var tl=mk('text',{x:left+6,y:pn.t+13,fill:T.muted,'font-size':10.5,'font-weight':'600'});tl.textContent=title;svg.appendChild(tl);for(var k=0;k<ticks.length;k++){var tv=ticks[k],py=pn.b-((tv-yMin)/Math.max(1e-9,yMax-yMin))*(pn.b-pn.t);svg.appendChild(mk('line',{x1:left,y1:py,x2:right,y2:py,stroke:T.grid,'stroke-width':1}));var lb=mk('text',{x:left-6,y:py+3.5,'text-anchor':'end',fill:T.muted,'font-size':9.5});lb.textContent=Number(tv).toFixed(yMax>=50?1:(yMax>2?3:2));svg.appendChild(lb);}}",
    "function drawPath(arr,pn,yMin,yMax,col,sw){var d='';for(var i=i0;i<=i1;i++){var v=arr[i];if(v==null||isNaN(v))continue;var px=mx(i),py=pn.b-((v-yMin)/Math.max(1e-9,yMax-yMin))*(pn.b-pn.t);d+=(d?' L ':'M ')+px.toFixed(1)+' '+py.toFixed(1);}if(d)svg.appendChild(mk('path',{d:d,fill:'none',stroke:col,'stroke-width':sw}));}",
    "var nMin=Infinity,nMax=-Infinity,vMax=CFG.vol_thresh||0.05;for(var i=i0;i<=i1;i++){var a=CFG.nav[i],b=CFG.ema_s[i],c=CFG.ema_l[i],vl=CFG.vol[i];if(a!=null){if(a<nMin)nMin=a;if(a>nMax)nMax=a;}if(b!=null){if(b<nMin)nMin=b;if(b>nMax)nMax=b;}if(c!=null){if(c<nMin)nMin=c;if(c>nMax)nMax=c;}if(vl!=null&&vl>vMax)vMax=vl;}var pad=Math.max(0.001,(nMax-nMin)*0.07);nMin-=pad;nMax+=pad;vMax*=1.10;",
    "drawPanelFrame(p1,nMin,nMax,[nMin+(nMax-nMin)*0.15,(nMin+nMax)*0.5,nMin+(nMax-nMin)*0.85],'Row 1 (55%): NAV + EMA'+CFG.ema_s_span+' + EMA'+CFG.ema_l_span+' + LOW/HIGH Signals');drawPath(CFG.ema_l,p1,nMin,nMax,T.ema_l,1.4);drawPath(CFG.ema_s,p1,nMin,nMax,T.ema_s,1.5);drawPath(CFG.nav,p1,nMin,nMax,T.nav,1.9);",
    "for(var j=i0;j<=i1;j++){if(CFG.sig[j]==='LOW'||CFG.sig[j]==='HIGH'){var sx=mx(j),sy=p1.b-((CFG.nav[j]-nMin)/Math.max(1e-9,nMax-nMin))*(p1.b-p1.t);var pts=CFG.sig[j]==='LOW'?(sx+','+(sy+1)+' '+(sx-4)+','+(sy+9)+' '+(sx+4)+','+(sy+9)):(sx+','+(sy-1)+' '+(sx-4)+','+(sy-9)+' '+(sx+4)+','+(sy-9));svg.appendChild(mk('polygon',{points:pts,fill:CFG.sig[j]==='LOW'?T.low:T.high}));}}",
    "drawPanelFrame(p2,0,1,[0.2,0.5,0.8],'Row 2 (22%): cum'+CFG.w_span+' Expanding Percentile (p)');var qly=p2.b-CFG.q_low*(p2.b-p2.t),qhy=p2.b-CFG.q_high*(p2.b-p2.t);svg.appendChild(mk('line',{x1:left,y1:qly,x2:right,y2:qly,stroke:T.low,'stroke-dasharray':'5,4','stroke-width':1.2}));svg.appendChild(mk('line',{x1:left,y1:qhy,x2:right,y2:qhy,stroke:T.high,'stroke-dasharray':'5,4','stroke-width':1.2}));drawPath(CFG.p,p2,0,1,T.pct,1.65);",
    "drawPanelFrame(p3,0,vMax,[0,CFG.vol_thresh,vMax*0.85],'Row 3 (23%): Annualized Volatility & Threshold');var vty=p3.b-(CFG.vol_thresh/Math.max(1e-9,vMax))*(p3.b-p3.t);svg.appendChild(mk('line',{x1:left,y1:vty,x2:right,y2:vty,stroke:T.high,'stroke-dasharray':'5,4','stroke-width':1.2}));drawPath(CFG.vol,p3,0,vMax,T.vol,1.65);",
    "var ticksN=Math.min(6,i1-i0+1);for(var ti=0;ti<ticksN;ti++){var di=Math.round(i0+(ti/Math.max(1,ticksN-1))*(i1-i0)),tx=mx(di);var xl=mk('text',{x:tx,y:p3.b+15,'text-anchor':ti===0?'start':(ti===ticksN-1?'end':'middle'),fill:T.muted,'font-size':10});xl.textContent=dates[di];svg.appendChild(xl);}",
    "if(dragX0!==null&&dragX1!==null&&Math.abs(dragX1-dragX0)>=5){var rx=Math.max(left,Math.min(dragX0,dragX1)),rw=Math.min(right,Math.max(dragX0,dragX1))-rx;for(var pi=0;pi<geom.panels.length;pi++){var gp=geom.panels[pi];svg.appendChild(mk('rect',{x:rx,y:gp.t,width:rw,height:gp.b-gp.t,fill:T.accent,'fill-opacity':0.15,stroke:T.accent,'stroke-width':1.1}));}}",
    "vlineEl=mk('line',{x1:left,y1:p1.t,x2:left,y2:p3.b,stroke:T.fg,'stroke-opacity':0.55,'stroke-dasharray':'3,3','stroke-width':1.2,display:'none'});svg.appendChild(vlineEl);if(hoverIdx!==null&&hoverIdx>=i0&&hoverIdx<=i1)setVLine(mx(hoverIdx),hoverIdx);}",
    "function pxToIdx(px){if(!geom)return 0;var t=Math.max(0,Math.min(1,(px-geom.left)/Math.max(1,geom.right-geom.left)));return Math.round(geom.i0+t*(geom.i1-geom.i0));}",
    "function localX(ev){return ev.clientX-svg.getBoundingClientRect().left;}",
    "svg.addEventListener('mousedown',function(ev){if(ev.button===0){dragX0=localX(ev);dragX1=dragX0;}});",
    "window.addEventListener('mousemove',function(ev){if(!geom)return;var x=localX(ev);if(dragX0!==null){dragX1=x;draw();return;}if(x>=geom.left&&x<=geom.right){hoverIdx=pxToIdx(x);var px=geom.left+((hoverIdx-geom.i0)/Math.max(1,geom.i1-geom.i0))*(geom.right-geom.left);setVLine(px,hoverIdx);}});",
    "window.addEventListener('mouseup',function(ev){if(dragX0===null||!geom)return;var x1=localX(ev),a=Math.min(dragX0,x1),b=Math.max(dragX0,x1);dragX0=null;dragX1=null;if(b-a>=6){var ia=pxToIdx(a),ib=pxToIdx(b);if(ib>ia){zStart=dates[ia];zEnd=dates[ib];draw();window.cloview.postMessage({source:'r',kind:'zoom',start:zStart,end:zEnd});return;}}draw();});",
    "function resetAll(){zStart=dates[0];zEnd=dates[n-1];draw();window.cloview.postMessage({source:'r',kind:'zoom-all',start:zStart,end:zEnd});}",
    "svg.addEventListener('dblclick',resetAll);document.getElementById('reset-btn').addEventListener('click',resetAll);window.addEventListener('resize',draw);",
    "window.cloview.onHostData(function(d){if(d&&d.zoom_start&&d.zoom_end){window.__hostZoomSeq=d.seq||(window.__hostZoomSeq+1);zStart=String(d.zoom_start);zEnd=String(d.zoom_end);draw();}});",
    "window.__fundZoomTo=function(s,e){zStart=String(s);zEnd=String(e);draw();window.cloview.postMessage({source:'r',kind:'zoom',start:zStart,end:zEnd});};",
    "draw();})();</script></body></html>"
  )
}

# ---------------------------------------------------------------------------
# JSON-RPC 2.0 handlers

row_to_list <- function(df, i) {
  list(
    date = df$date[i],
    nav = df$nav[i],
    ret = if (is.na(df$ret[i])) NULL else df$ret[i],
    cumW = if (is.na(df$cumW[i])) NULL else df$cumW[i],
    p = if (is.na(df$p[i])) NULL else df$p[i],
    ema_s = df$ema_s[i],
    ema_l = df$ema_l[i],
    vol = if (is.na(df$vol[i])) NULL else df$vol[i],
    raw_sig = df$raw_sig[i],
    low_run = as.integer(df$low_run[i]),
    high_run = as.integer(df$high_run[i]),
    signal_final = df$signal_final[i]
  )
}

handle_fund_analyze <- function(id, params) {
  tryCatch({
    ws <- ensure_workspace_seeded(params$workspace_dir)
    code <- trimws(as.character(params$fund_code %||% "110011")); if (!nzchar(code)) code <- "110011"
    fname <- resolve_fund_name(ws, code, params$fund_name)
    params$fund_code <- code
    comp <- load_and_compute_signals(params)
    df <- comp$df
    n <- nrow(df)
    if (n == 0L) {
      return(result_msg(id, list(
        fund_code = code, fund_name = fname, row_count = 0L, full_start = "", full_end = "",
        zoom_start = "", zoom_end = "", window_day_count = 0L, latest_date = "", latest_nav = 0.0,
        latest_signal = SIG_WAIT, vol_thresh = 0.0, window_return_pct = 0.0, max_drawdown_pct = 0.0,
        low_signal_count = 0L, high_signal_count = 0L, recent_signals = list(), tail_rows = list(),
        watchlist = read_watchlist(ws)
      )))
    }
    win <- slice_window_df(df, params$zoom_start, params$zoom_end)
    sl <- win$sliced; m <- nrow(sl)
    win_ret <- if (m >= 2L && sl$nav[1L] > 0) ((sl$nav[m] / sl$nav[1L]) - 1.0) * 100.0 else 0.0
    peaks <- cummax(sl$nav)
    dds <- ifelse(peaks > 0, (sl$nav / peaks - 1.0) * 100.0, 0.0)
    max_dd <- min(0.0, min(dds, na.rm = TRUE))
    low_cnt <- sum(sl$signal_final == SIG_LOW)
    high_cnt <- sum(sl$signal_final == SIG_HIGH)

    events <- list()
    prev_s <- SIG_WAIT
    for (i in seq_len(n)) {
      cur_s <- df$signal_final[i]
      if (!identical(cur_s, prev_s) && (identical(cur_s, SIG_LOW) || identical(cur_s, SIG_HIGH))) {
        events[[length(events) + 1L]] <- list(
          date = df$date[i], nav = df$nav[i], signal = cur_s,
          signal_code = signal_code(cur_s),
          p = if (is.na(df$p[i])) NULL else df$p[i],
          vol = if (is.na(df$vol[i])) NULL else df$vol[i]
        )
      }
      prev_s <- cur_s
    }
    if (length(events) > 0L) {
      events <- rev(events)
      if (length(events) > 14L) events <- events[1L:14L]
    }
    t_idxs <- seq.int(max(1L, m - 24L), m)
    tail_rows <- lapply(t_idxs, function(idx) row_to_list(sl, idx))

    result_msg(id, list(
      fund_code = code, fund_name = fname, row_count = n,
      full_start = df$date[1L], full_end = df$date[n],
      zoom_start = win$zoom_start, zoom_end = win$zoom_end,
      window_day_count = m,
      latest_date = df$date[n], latest_nav = df$nav[n], latest_signal = df$signal_final[n],
      vol_thresh = comp$vol_thresh,
      window_return_pct = win_ret, max_drawdown_pct = max_dd,
      low_signal_count = as.integer(low_cnt), high_signal_count = as.integer(high_cnt),
      recent_signals = events, tail_rows = tail_rows,
      watchlist = read_watchlist(ws), params = comp$params
    ))
  }, error = function(e) error_msg(id, -32020, conditionMessage(e)))
}

handle_fund_fetch <- function(id, params) {
  tryCatch({
    code <- trimws(as.character(params$code %||% params$fund_code %||% ""))
    if (!nzchar(code)) return(error_msg(id, -32602, "fund/fetch requires a non-empty code or ticker"))
    ws <- ensure_workspace_seeded(params$workspace_dir)
    csv_f <- file.path(ws, paste0(code, ".csv"))
    ex_txt <- if (file.exists(csv_f)) read_utf8_text(csv_f) else NULL
    ex_df <- if (!is.null(ex_txt)) parse_flexible_nav_csv(ex_txt) else data.frame(date = character(), nav = numeric(), stringsAsFactors = FALSE)
    incremental <- identical(tolower(trimws(as.character(params$mode %||% "full"))), "incremental")
    auto_next <- if (incremental && !is.null(ex_txt)) normalize_date_str(next_date_from_csv(ex_txt)) else NULL
    start_iso <- normalize_date_str(params$start_date) %||% auto_next
    today_iso <- format(as.Date(Sys.time(), tz = "UTC"), "%Y-%m-%d")
    end_iso <- normalize_date_str(params$end_date) %||% (if (incremental) today_iso else NULL)
    crawled <- if (incremental && !is.null(start_iso) && !is.null(end_iso) && start_iso > end_iso) {
      list(name = NULL, df = data.frame(date = character(), nav = numeric(), stringsAsFactors = FALSE), source = "up-to-date")
    } else {
      crawl_fund(code, params$source, start_iso, end_iso, incremental)
    }
    merged <- merge_nav_df(c(ex_df$date, crawled$df$date), c(ex_df$nav, crawled$df$nav))
    last_d <- if (nrow(merged) > 0L) tail(merged$date, 1L) else ""
    intraday <- if (isTRUE(params$fetch_intraday) && is_cn_code(code)) fetch_tiantian_intraday(code) else NULL
    intraday_added <- !is.null(intraday) && (intraday$gzdate > last_d)
    if (intraday_added) {
      merged <- merge_nav_df(c(merged$date, intraday$gzdate), c(merged$nav, intraday$gsz))
    }
    dec <- if (nrow(merged) > 0L && tail(merged$nav, 1L) > 25.0) 2L else 4L
    write_utf8_lines(csv_f, format_nav_csv_lines(merged, dec))
    rm(list = ls(envir = SIGNAL_CACHE), envir = SIGNAL_CACHE)
    res_nm <- crawled$name %||% (if (!is.null(intraday)) intraday$name else NULL) %||% resolve_fund_name(ws, code)
    wl <- upsert_watchlist(ws, code, res_nm)
    result_msg(id, list(
      code = code, name = resolve_fund_name(ws, code, res_nm),
      source_used = crawled$source,
      added_rows = max(0L, nrow(merged) - nrow(ex_df)),
      total_rows = nrow(merged),
      start_date = if (nrow(merged) > 0L) merged$date[1L] else "",
      end_date = if (nrow(merged) > 0L) tail(merged$date, 1L) else "",
      intraday_appended = intraday_added,
      csv_path = normalizePath(csv_f, winslash = "/"),
      watchlist = wl
    ))
  }, error = function(e) error_msg(id, -32010, conditionMessage(e)))
}

handle_fund_import_csv <- function(id, params) {
  tryCatch({
    src_p <- trimws(as.character(params$source_path %||% params$path %||% ""))
    if (!nzchar(src_p) || !file.exists(src_p)) return(error_msg(id, -32602, paste("CSV file does not exist:", src_p)))
    raw_code <- trimws(as.character(params$code %||% ""))
    if (!nzchar(raw_code)) raw_code <- tools::file_path_sans_ext(basename(src_p))
    code <- gsub("[^A-Za-z0-9._-]", "_", raw_code)
    df <- parse_flexible_nav_csv(read_utf8_text(src_p))
    if (nrow(df) == 0L) return(error_msg(id, -32015, "Imported CSV contains no valid (date, nav) rows"))
    ws <- ensure_workspace_seeded(params$workspace_dir)
    dst_f <- file.path(ws, paste0(code, ".csv"))
    dec <- if (tail(df$nav, 1L) > 25.0) 2L else 4L
    write_utf8_lines(dst_f, format_nav_csv_lines(df, dec))
    rm(list = ls(envir = SIGNAL_CACHE), envir = SIGNAL_CACHE)
    wl <- upsert_watchlist(ws, code, params$name %||% code)
    result_msg(id, list(
      code = code, name = resolve_fund_name(ws, code, params$name),
      total_rows = nrow(df), start_date = df$date[1L], end_date = tail(df$date, 1L),
      csv_path = normalizePath(dst_f, winslash = "/"), watchlist = wl
    ))
  }, error = function(e) error_msg(id, -32015, conditionMessage(e)))
}

handle_fund_export_csv <- function(id, params) {
  tryCatch({
    mode <- if (identical(tolower(trimws(as.character(params$mode %||% "signals"))), "nav")) "nav" else "signals"
    code <- trimws(as.character(params$fund_code %||% "110011")); if (!nzchar(code)) code <- "110011"
    ws <- ensure_workspace_seeded(params$workspace_dir)
    tp <- trimws(as.character(params$target_path %||% params$path %||% ""))
    target <- if (nzchar(tp)) tp else file.path(ws, "exports", sprintf("%s-%s.csv", code, mode))
    params$fund_code <- code
    comp <- load_and_compute_signals(params)
    if (identical(mode, "nav")) {
      clean <- prepare_nav_df(comp$raw_df, params)
      dec <- if (nrow(clean) > 0L && tail(clean$nav, 1L) > 25.0) 2L else 4L
      write_utf8_lines(target, format_nav_csv_lines(clean, dec))
      result_msg(id, list(path = normalizePath(target, winslash = "/"), rows = nrow(clean), mode = "nav"))
    } else {
      write_utf8_lines(target, format_signals_csv_lines(comp$df))
      result_msg(id, list(path = normalizePath(target, winslash = "/"), rows = nrow(comp$df), mode = "signals"))
    }
  }, error = function(e) error_msg(id, -32016, conditionMessage(e)))
}

handle_plot_render <- function(id, params) {
  if (!is.list(params)) return(error_msg(id, -32602, "params must be an object"))
  pname <- as.character(params$plot %||% "")
  if (!(pname %in% PLOTS)) return(error_msg(id, -32602, sprintf("unknown plot '%s'", pname), list(plots = I(PLOTS))))
  width <- as.numeric(params$width %||% 760)
  height <- as.numeric(params$height %||% 220)
  scale <- as.numeric(params$scale %||% 2)
  stem <- gsub("[^A-Za-z0-9_-]", "_", sub("-[0-9]+$", "", as.character(params$tag %||% pname)))
  COUNTER <<- COUNTER + 1L
  path <- file.path(OUT_DIR, sprintf("%s-%d-%d.png", stem, Sys.getpid(), COUNTER))
  started <- proc.time()[["elapsed"]]
  res <- tryCatch({
    out <- NULL
    console <- utils::capture.output({
      out <- render_fund_plot(path, pname, params$options %||% list(), width, height, scale)
    })
    if (length(console)) message(paste(console, collapse = "\n"))
    forget_old_files(stem, path)
    result_msg(id, list(
      path = normalizePath(path, winslash = "/"),
      width_px = out$width_px, height_px = out$height_px, format = "png",
      ms = as.integer(round(1000 * (proc.time()[["elapsed"]] - started))),
      coordmap = out$coordmap
    ))
  }, error = function(e) {
    unlink(path)
    error_msg(id, -32050, conditionMessage(e), list(plot = pname))
  })
  res
}

handle_widget_render <- function(id, params) {
  if (!is.list(params)) return(error_msg(id, -32602, "params must be an object"))
  wname <- as.character(params$widget %||% "")
  if (!(wname %in% WIDGETS)) return(error_msg(id, -32602, sprintf("unknown widget '%s'", wname), list(widgets = I(WIDGETS))))
  width <- as.integer(round(as.numeric(params$width %||% 780)))
  height <- as.integer(round(as.numeric(params$height %||% 540)))
  stem <- gsub("[^A-Za-z0-9_-]", "_", sub("-[0-9]+$", "", as.character(params$tag %||% wname)))
  COUNTER <<- COUNTER + 1L
  path <- file.path(OUT_DIR, sprintf("widget-%s-%d-%d.html", stem, Sys.getpid(), COUNTER))
  started <- proc.time()[["elapsed"]]
  tryCatch({
    lines <- render_3panel_widget_html(params$options %||% list(), width, height)
    write_utf8_lines(path, lines)
    forget_old_files(paste0("widget-", stem), path)
    result_msg(id, list(
      path = normalizePath(path, winslash = "/"),
      widget = wname, format = "html", width = width, height = height,
      ms = as.integer(round(1000 * (proc.time()[["elapsed"]] - started)))
    ))
  }, error = function(e) {
    unlink(path)
    error_msg(id, -32050, conditionMessage(e), list(widget = wname))
  })
}

repeat {
  line <- read_message_line()
  if (length(line) == 0L) break
  if (!nzchar(trimws(line))) next
  msg <- tryCatch(jsonlite::fromJSON(line, simplifyVector = FALSE), error = function(e) NULL)
  if (!is.list(msg) || is.null(names(msg))) {
    send(error_msg(NULL, -32700, "parse error"))
    next
  }
  method <- msg$method
  id <- msg$id
  if (is.null(method) || is.null(id)) next
  params <- msg$params %||% list()
  if (identical(method, "$/initialize")) {
    send(result_msg(id, list(
      protocol = PROTOCOL, name = "cloview-fund-r", version = VERSION,
      methods = I(c("fund/analyze", "fund/fetch", "fund/import-csv", "fund/export-csv",
                    "plot/render", "plot/list", "widget/render", "widget/list")),
      r = R.version.string,
      engine = "R Quant + ragg/grid + Shared-X SVG"
    )))
  } else if (identical(method, "$/ping")) {
    send(result_msg(id, "pong"))
  } else if (identical(method, "$/shutdown")) {
    send(result_msg(id, NULL))
    break
  } else if (identical(method, "plot/list")) {
    send(result_msg(id, I(PLOTS)))
  } else if (identical(method, "widget/list")) {
    send(result_msg(id, I(WIDGETS)))
  } else if (identical(method, "fund/analyze")) {
    send(handle_fund_analyze(id, params))
  } else if (identical(method, "fund/fetch")) {
    send(handle_fund_fetch(id, params))
  } else if (identical(method, "fund/import-csv")) {
    send(handle_fund_import_csv(id, params))
  } else if (identical(method, "fund/export-csv")) {
    send(handle_fund_export_csv(id, params))
  } else if (identical(method, "plot/render")) {
    send(handle_plot_render(id, params))
  } else if (identical(method, "widget/render")) {
    send(handle_widget_render(id, params))
  } else {
    send(error_msg(id, -32601, paste("unknown method", method)))
  }
}
close(input)
quit(save = "no", status = 0)
