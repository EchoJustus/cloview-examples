# Analytics Workbench R plots and interactive htmlwidgets (loaded by cloview-core's backend.R).
# Speaks protocol "cloview-bridge/1" via backend.R:
#   plot_cohort_bars          -> Tier 1 PNG + discrete bar coordmap
#   plot_trend_fit            -> Tier 1 PNG + continuous point coordmap + OLS linear fit
#   widget_cohort_interactive -> Tier 2 plotly (or ggiraph fallback) HTML bundle + window.cloview bridge

if (!exists("%||%", envir = baseenv())) {
  `%||%` <- function(a, b) if (is.null(a)) b else a
}

non_empty_str <- function(x, fallback) {
  if (is.character(x) && length(x) == 1L && !is.na(x) && nzchar(trimws(x))) trimws(x) else fallback
}

analytics_theme_tokens <- function(options) {
  dark <- identical(as.character(options$theme %||% "light"), "dark")
  bg_col <- non_empty_str(options$bg, if (dark) "#161B22" else "#FFFFFF")
  fg_col <- non_empty_str(options$fg, if (dark) "#E6EDF3" else "#1F2328")
  muted_col <- non_empty_str(options$muted, if (dark) "#8B949E" else "#57606A")
  grid_col <- non_empty_str(options$grid, if (dark) "#30363D" else "#EAEEF2")
  list(
    dark = dark,
    bg = bg_col,
    panel_bg = non_empty_str(options$panel_bg, bg_col),
    fg = fg_col,
    muted = muted_col,
    grid = grid_col,
    accent = non_empty_str(options$accent, if (dark) "#479EF5" else "#0F6CBD"),
    fit = non_empty_str(options$fit_colour, if (dark) "#F5B747" else "#D97706")
  )
}

apply_analytics_gg_theme <- function(p, tok) {
  p +
    ggplot2::theme_minimal(base_size = 12) +
    ggplot2::theme(
      plot.background = ggplot2::element_rect(fill = tok$bg, colour = NA),
      panel.background = ggplot2::element_rect(fill = tok$panel_bg, colour = NA),
      panel.grid.major.x = ggplot2::element_blank(),
      panel.grid.minor = ggplot2::element_blank(),
      panel.grid.major.y = ggplot2::element_line(colour = tok$grid, linewidth = 0.45),
      plot.title = ggplot2::element_text(colour = tok$fg, face = "bold", size = 12.5),
      plot.subtitle = ggplot2::element_text(colour = tok$muted, size = 10),
      axis.title = ggplot2::element_text(colour = tok$muted, size = 10.5),
      axis.text = ggplot2::element_text(colour = tok$fg, size = 10),
      plot.margin = ggplot2::margin(12, 16, 10, 12)
    )
}

plot_cohort_bars <- function(data, options) {
  if (nrow(data) == 0L || ncol(data) < 2L) {
    stop("cohort_bars requires non-empty category and value columns")
  }
  tok <- analytics_theme_tokens(options)
  cat_col <- if ("category" %in% names(data)) "category" else (options$x %||% names(data)[1L])
  val_col <- if ("value" %in% names(data)) "value" else (options$y %||% names(data)[2L])
  cats <- as.character(data[[cat_col]])
  vals <- as.numeric(data[[val_col]])
  df <- data.frame(
    category = factor(cats, levels = unique(cats)),
    value = vals,
    stringsAsFactors = FALSE
  )
  if (requireNamespace("ggplot2", quietly = TRUE)) {
    g <- ggplot2::ggplot(df, ggplot2::aes(x = category, y = value)) +
      ggplot2::geom_col(fill = tok$accent, width = 0.66) +
      ggplot2::scale_y_continuous(expand = ggplot2::expansion(mult = c(0, 0.08))) +
      ggplot2::labs(
        title = options$title %||% NULL,
        subtitle = options$subtitle %||% NULL,
        x = options$x_label %||% NULL,
        y = options$y_label %||% NULL
      )
    apply_analytics_gg_theme(g, tok)
  } else {
    graphics::par(bg = tok$bg, fg = tok$fg, col.axis = tok$fg, col.lab = tok$muted, col.main = tok$fg)
    graphics::barplot(
      vals,
      names.arg = cats,
      col = tok$accent,
      border = NA,
      main = options$title %||% "",
      xlab = options$x_label %||% "",
      ylab = options$y_label %||% ""
    )
  }
}

plot_trend_fit <- function(data, options) {
  if (nrow(data) == 0L) {
    stop("trend_fit requires non-empty step and metric data")
  }
  tok <- analytics_theme_tokens(options)
  step_col <- if ("step" %in% names(data)) "step" else (options$x %||% names(data)[1L])
  met_col <- if ("metric" %in% names(data)) "metric" else (options$y %||% names(data)[2L])
  has_cohort <- "cohort" %in% names(data)
  df <- data.frame(
    step = as.numeric(data[[step_col]]),
    metric = as.numeric(data[[met_col]]),
    cohort = if (has_cohort) as.character(data[["cohort"]]) else rep("All", nrow(data)),
    stringsAsFactors = FALSE
  )
  multi_cohort <- length(unique(df$cohort)) > 1L
  if (requireNamespace("ggplot2", quietly = TRUE)) {
    g <- ggplot2::ggplot(df, ggplot2::aes(x = step, y = metric))
    if (multi_cohort) {
      g <- g +
        ggplot2::geom_line(
          ggplot2::aes(group = cohort),
          colour = tok$accent,
          alpha = 0.34,
          linewidth = 0.75
        ) +
        ggplot2::geom_point(colour = tok$accent, size = 2.0, alpha = 0.88)
    } else {
      g <- g +
        ggplot2::geom_line(colour = tok$accent, linewidth = 0.95) +
        ggplot2::geom_point(colour = tok$accent, size = 2.3)
    }
    if (nrow(df) >= 2L && length(unique(df$step)) >= 2L) {
      g <- g +
        ggplot2::geom_smooth(
          data = df,
          mapping = ggplot2::aes(x = step, y = metric),
          inherit.aes = FALSE,
          method = "lm",
          formula = y ~ x,
          se = FALSE,
          n = 2L,
          colour = tok$fit,
          linewidth = 1.15,
          linetype = "dashed"
        )
    }
    g <- g +
      ggplot2::labs(
        title = options$title %||% NULL,
        subtitle = options$subtitle %||% NULL,
        x = options$x_label %||% "Step",
        y = options$y_label %||% "Metric"
      )
    apply_analytics_gg_theme(g, tok) +
      ggplot2::theme(panel.grid.major.x = ggplot2::element_line(colour = tok$grid, linewidth = 0.35))
  } else {
    graphics::par(bg = tok$bg, fg = tok$fg, col.axis = tok$fg, col.lab = tok$muted, col.main = tok$fg)
    graphics::plot(
      df$step,
      df$metric,
      type = if (multi_cohort) "p" else "o",
      col = tok$accent,
      pch = 16,
      main = options$title %||% "",
      xlab = options$x_label %||% "Step",
      ylab = options$y_label %||% "Metric"
    )
    if (nrow(df) >= 2L && length(unique(df$step)) >= 2L) {
      graphics::abline(stats::lm(metric ~ step, data = df), col = tok$fit, lwd = 2, lty = 2)
    }
  }
}

widget_cohort_interactive <- function(data, options) {
  if (nrow(data) == 0L || ncol(data) < 2L) {
    stop("cohort_interactive requires non-empty category and value columns")
  }
  tok <- analytics_theme_tokens(options)
  cat_col <- if ("category" %in% names(data)) "category" else (options$x %||% names(data)[1L])
  val_col <- if ("value" %in% names(data)) "value" else (options$y %||% names(data)[2L])
  cats <- as.character(data[[cat_col]])
  vals <- as.numeric(data[[val_col]])

  if (requireNamespace("plotly", quietly = TRUE)) {
    df <- data.frame(
      category = factor(cats, levels = unique(cats)),
      value = vals,
      key = cats,
      stringsAsFactors = FALSE
    )
    p <- plotly::plot_ly(
      df,
      x = ~category,
      y = ~value,
      customdata = ~key,
      type = "bar",
      marker = list(color = tok$accent)
    )
    p <- plotly::layout(
      p,
      title = list(
        text = as.character(options$title %||% ""),
        font = list(size = 13, color = tok$fg)
      ),
      dragmode = as.character(options$dragmode %||% "select"),
      paper_bgcolor = tok$bg,
      plot_bgcolor = tok$panel_bg,
      font = list(color = tok$fg),
      xaxis = list(title = as.character(options$x_label %||% ""), gridcolor = tok$grid),
      yaxis = list(title = as.character(options$y_label %||% ""), gridcolor = tok$grid),
      margin = list(l = 52, r = 18, t = 38, b = 44)
    )
    return(plotly::config(p, displaylogo = FALSE))
  }

  if (requireNamespace("ggplot2", quietly = TRUE) && requireNamespace("ggiraph", quietly = TRUE)) {
    df <- data.frame(
      category = factor(cats, levels = unique(cats)),
      value = vals,
      tip = paste0(cats, ": ", vals),
      data_id = cats,
      stringsAsFactors = FALSE
    )
    g <- ggplot2::ggplot(df, ggplot2::aes(x = category, y = value)) +
      ggiraph::geom_col_interactive(
        ggplot2::aes(tooltip = tip, data_id = data_id),
        fill = tok$accent,
        width = 0.66
      ) +
      ggplot2::labs(
        title = options$title %||% NULL,
        x = options$x_label %||% NULL,
        y = options$y_label %||% NULL
      )
    g <- apply_analytics_gg_theme(g, tok)
    return(ggiraph::girafe(
      ggobj = g,
      width_svg = as.numeric(options$width_svg %||% 6.67),
      height_svg = as.numeric(options$height_svg %||% 3.75),
      options = list(
        ggiraph::opts_selection(type = "multiple", only_shiny = FALSE),
        ggiraph::opts_sizing(rescale = TRUE, width = 1)
      )
    ))
  }

  stop("either plotly or ggiraph (+ ggplot2) is required for widget_cohort_interactive")
}
