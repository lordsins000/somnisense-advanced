"""Reproducible patient-grouped nested CV baselines for Phase 4A physiological pipelines."""

from __future__ import annotations

from collections import defaultdict
from typing import Optional, Sequence

import numpy as np
import pandas as pd
from catboost import CatBoostClassifier
from interpret.glassbox import ExplainableBoostingClassifier
from sklearn.impute import SimpleImputer
from sklearn.linear_model import LogisticRegression
from sklearn.metrics import average_precision_score, f1_score
from sklearn.model_selection import StratifiedGroupKFold
from sklearn.pipeline import Pipeline
from sklearn.preprocessing import StandardScaler


def build_patient_stratification_labels(
    patient_ids: Sequence[str],
    y: np.ndarray,
    n_strata: int = 4,
) -> np.ndarray:
    """Assign each window the patient-level event-rate quantile stratum for StratifiedGroupKFold."""
    by_pid: dict[str, list[int]] = defaultdict(list)
    for idx, pid in enumerate(patient_ids):
        by_pid[str(pid)].append(idx)

    pid_rates = {pid: float(np.mean(y[idxs])) for pid, idxs in by_pid.items()}
    rates_arr = np.asarray([pid_rates[p] for p in sorted(pid_rates.keys())], dtype=np.float64)
    quantiles = np.quantile(rates_arr, np.linspace(0.0, 1.0, n_strata + 1))

    pid_to_stratum: dict[str, int] = {}
    for pid, rate in pid_rates.items():
        stratum = int(np.searchsorted(quantiles[1:-1], rate, side="right"))
        pid_to_stratum[pid] = stratum

    return np.asarray([pid_to_stratum[str(pid)] for pid in patient_ids], dtype=np.int64)


def make_logreg_pipeline(
    c_value: float = 1.0,
    class_weight: Optional[str] = None,
    random_state: int = 42,
) -> Pipeline:
    """Create strict fold-isolated median-imputer + scaler + L2 LogisticRegression pipeline."""
    return Pipeline(
        steps=[
            ("imputer", SimpleImputer(strategy="median", keep_empty_features=True)),
            ("scaler", StandardScaler()),
            (
                "clf",
                LogisticRegression(
                    C=c_value,
                    class_weight=class_weight,
                    max_iter=1000,
                    random_state=random_state,
                ),
            ),
        ]
    )


def make_catboost_model(depth: int = 6, iterations: int = 300, random_state: int = 42) -> CatBoostClassifier:
    """Create CatBoost classifier preserving native NaN handling."""
    return CatBoostClassifier(
        iterations=iterations,
        depth=depth,
        learning_rate=0.08,
        loss_function="Logloss",
        random_seed=random_state,
        thread_count=-1,
        verbose=0,
        allow_writing_files=False,
    )


def make_ebm_model(interactions: int = 0, random_state: int = 42) -> ExplainableBoostingClassifier:
    """Create glass-box Explainable Boosting Machine classifier (additive, fast on Windows)."""
    return ExplainableBoostingClassifier(
        interactions=interactions,
        max_bins=128,
        outer_bags=2,
        max_rounds=250,
        random_state=random_state,
        n_jobs=1,
    )


def _select_inner_threshold(y_true: np.ndarray, y_prob: np.ndarray) -> float:
    best_thr = 0.5
    best_f1 = -1.0
    for thr in np.linspace(0.10, 0.70, 31):
        score = float(f1_score(y_true, (y_prob >= thr).astype(np.int64), zero_division=0))
        if score > best_f1:
            best_f1 = score
            best_thr = float(thr)
    return round(best_thr, 4)


def _fit_and_predict_model(
    model_kind: str,
    param_val: float | int,
    X_tr: np.ndarray,
    y_tr: np.ndarray,
    X_te: np.ndarray,
    random_state: int,
) -> tuple[object, np.ndarray]:
    if model_kind == "logreg":
        model = make_logreg_pipeline(c_value=float(param_val), random_state=random_state)
        model.fit(X_tr, y_tr)
        return model, model.predict_proba(X_te)[:, 1]
    if model_kind == "catboost":
        model = make_catboost_model(depth=int(param_val), random_state=random_state)
        model.fit(X_tr, y_tr)
        return model, model.predict_proba(X_te)[:, 1]
    if model_kind == "ebm":
        model = make_ebm_model(interactions=int(param_val), random_state=random_state)
        model.fit(X_tr, y_tr)
        return model, model.predict_proba(X_te)[:, 1]
    raise ValueError(f"Unsupported model_kind={model_kind!r}")


def run_nested_patient_grouped_cv(
    df: pd.DataFrame,
    feature_cols: Sequence[str],
    *,
    model_kind: str = "logreg",
    n_outer: int = 5,
    n_inner: int = 4,
    param_grid: Optional[Sequence[float | int]] = None,
    random_state: int = 42,
) -> dict:
    """Execute strict nested patient-grouped CV with train-only preprocessing and tuning."""
    if param_grid is None:
        if model_kind == "logreg":
            param_grid = (0.01, 0.1, 1.0, 10.0)
        elif model_kind == "catboost":
            param_grid = (4, 6)
        elif model_kind == "ebm":
            param_grid = (0,)
        else:
            raise ValueError(f"Unsupported model_kind={model_kind!r}")

    groups = df["patient_id"].to_numpy()
    y = df["target_label"].to_numpy(dtype=np.int64)
    if not np.all(np.isin(y, (0, 1))):
        raise ValueError("run_nested_patient_grouped_cv requires binary target_label in {0, 1} (filter -1 IGNORE rows first).")
    X = df[list(feature_cols)].to_numpy(dtype=np.float64)
    strata = build_patient_stratification_labels(
        groups, y, n_strata=min(4, max(2, len(np.unique(groups)) // 5))
    )

    outer_cv = StratifiedGroupKFold(n_splits=n_outer)
    oof_prob = np.zeros(len(df), dtype=np.float64)
    oof_pred_tuned = np.zeros(len(df), dtype=np.int64)
    fold_records: list[dict] = []
    importance_list: list[np.ndarray] = []

    for fold_idx, (tr_idx, te_idx) in enumerate(outer_cv.split(X, strata, groups)):
        tr_groups = groups[tr_idx]
        te_groups = groups[te_idx]
        assert set(tr_groups).isdisjoint(set(te_groups)), "Patient leakage across outer split!"

        X_tr, y_tr = X[tr_idx], y[tr_idx]
        X_te = X[te_idx]
        strata_tr = strata[tr_idx]

        inner_splits = 2 if len(param_grid) == 1 else min(n_inner, len(np.unique(tr_groups)))
        inner_cv = StratifiedGroupKFold(n_splits=inner_splits)

        best_param = param_grid[0]
        best_inner_auprc = -1.0
        best_inner_oof = np.full(len(tr_idx), 0.5, dtype=np.float64)

        for p_val in param_grid:
            inner_oof = np.zeros(len(tr_idx), dtype=np.float64)
            for itr, iva in inner_cv.split(X_tr, strata_tr, tr_groups):
                assert set(tr_groups[itr]).isdisjoint(set(tr_groups[iva])), "Patient leakage in inner CV!"
                _, iva_prob = _fit_and_predict_model(
                    model_kind, p_val, X_tr[itr], y_tr[itr], X_tr[iva], random_state
                )
                inner_oof[iva] = iva_prob
            auprc = float(average_precision_score(y_tr, inner_oof))
            if auprc > best_inner_auprc:
                best_inner_auprc = auprc
                best_param = p_val
                best_inner_oof = inner_oof

        tuned_thr = _select_inner_threshold(y_tr, best_inner_oof)
        final_model, te_prob = _fit_and_predict_model(
            model_kind, best_param, X_tr, y_tr, X_te, random_state
        )
        oof_prob[te_idx] = te_prob
        oof_pred_tuned[te_idx] = (te_prob >= tuned_thr).astype(np.int64)

        if model_kind == "logreg":
            importance_list.append(final_model.named_steps["clf"].coef_[0].copy())
        elif model_kind == "catboost":
            importance_list.append(np.asarray(final_model.get_feature_importance(), dtype=np.float64))
        elif model_kind == "ebm":
            # Main-effect importances aligned to feature_cols
            imp = np.asarray(final_model.term_importances()[: len(feature_cols)], dtype=np.float64)
            importance_list.append(imp)

        fold_records.append(
            {
                "fold": fold_idx,
                "n_train_patients": int(len(np.unique(tr_groups))),
                "n_test_patients": int(len(np.unique(te_groups))),
                "n_train_windows": int(len(tr_idx)),
                "n_test_windows": int(len(te_idx)),
                "selected_param": best_param,
                "inner_oof_auprc": round(best_inner_auprc, 4),
                "inner_tuned_threshold": tuned_thr,
            }
        )

    mean_imp = np.mean(np.vstack(importance_list), axis=0)
    feature_importances = {
        col: round(float(val), 4)
        for col, val in sorted(zip(feature_cols, mean_imp), key=lambda kv: -abs(kv[1]))
    }
    return {
        "model_name": model_kind,
        "oof_prob": oof_prob,
        "oof_pred_tuned": oof_pred_tuned,
        "fold_records": fold_records,
        "feature_importances": feature_importances,
    }


def run_nested_patient_grouped_logreg(
    df: pd.DataFrame,
    feature_cols: Sequence[str],
    *,
    n_outer: int = 5,
    n_inner: int = 4,
    c_grid: Sequence[float] = (0.01, 0.1, 1.0, 10.0),
    random_state: int = 42,
) -> dict:
    """Backward-compatible wrapper for nested patient-grouped L2 Logistic Regression."""
    res = run_nested_patient_grouped_cv(
        df,
        feature_cols,
        model_kind="logreg",
        n_outer=n_outer,
        n_inner=n_inner,
        param_grid=c_grid,
        random_state=random_state,
    )
    res["model_name"] = "LogisticRegression"
    res["mean_standardized_coefs"] = res.pop("feature_importances")
    return res
