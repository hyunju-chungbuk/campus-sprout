(() => {
    "use strict";

    const refreshButton = document.getElementById("refresh-button");
    const notice = document.getElementById("notice");
    const updated = document.getElementById("updated");
    const serverBadge = document.getElementById("server-status");
    const databaseBadge = document.getElementById("database-status");
    const metricCells = document.querySelectorAll("[data-metric]");
    const pagerSections = ["missions", "users", "batches"];
    const pageNumbers = { missions: 1, users: 1, batches: 1 };
    const number = new Intl.NumberFormat("ko-KR", { maximumFractionDigits: 2 });
    const time = new Intl.DateTimeFormat("ko-KR", {
        timeZone: "Asia/Seoul", hourCycle: "h23", hour: "2-digit", minute: "2-digit", second: "2-digit",
    });
    const dateTime = new Intl.DateTimeFormat("ko-KR", {
        timeZone: "Asia/Seoul", hourCycle: "h23", year: "numeric", month: "2-digit", day: "2-digit",
        hour: "2-digit", minute: "2-digit", second: "2-digit",
    });
    const missionLabels = new Map([["collecting", "수집 중"], ["completed", "완료"]]);
    const gradeLabels = new Map([["basic", "일반"], ["advanced", "고급"], ["premium", "최고급"]]);
    const stageLabels = new Map([["sprout", "새싹"], ["growing", "성장"], ["flowering", "개화"]]);
    const temperatureLabels = new Map([["low", "저온"], ["normal", "적정"], ["high", "고온"]]);
    const co2Labels = new Map([["low", "낮음"], ["normal", "보통"], ["high", "높음"]]);
    const unavailable = "—";
    let activeRequest = null;
    let hasSnapshot = false;

    function numeric(value) {
        return Number.isFinite(value) ? number.format(value) : unavailable;
    }

    function date(value) {
        const stamp = Date.parse(value);
        return Number.isFinite(stamp) ? dateTime.format(stamp) : unavailable;
    }

    function label(labels, value) {
        return labels.get(value) ?? value ?? unavailable;
    }

    function textCell(value, className) {
        const cell = document.createElement("td");
        cell.textContent = value;
        if (className) cell.className = className;
        return cell;
    }

    const tableCells = {
        measurements: (row) => [
            textCell(row.sensor_id), textCell(numeric(row.temperature_c)), textCell(numeric(row.co2_ppm)),
            textCell(date(row.measured_at)), textCell(numeric(row.rssi)),
        ],
        missions: (row) => [
            textCell(row.mission_id, "identifier"), textCell(row.user, "identifier"),
            textCell(label(missionLabels, row.state)), textCell(numeric(row.sensor_count)),
            textCell(row.selected_sensors.join(", ") || unavailable, "sensors"),
            textCell(numeric(row.average_distance_m)), textCell(label(gradeLabels, row.reward_grade)),
        ],
        users: (row) => [
            textCell(row.user, "identifier"), textCell(numeric(row.growth)), textCell(label(stageLabels, row.stage)),
            textCell(label(temperatureLabels, row.temperature_state)), textCell(label(co2Labels, row.co2_state)),
            textCell(numeric(row.basic)), textCell(numeric(row.advanced)), textCell(numeric(row.premium)),
        ],
        batches: (row) => [
            textCell(row.batch, "identifier"), textCell(row.user, "identifier"),
            textCell(numeric(row.accepted)), textCell(numeric(row.rejected)),
        ],
    };

    function renderTable(section, items, emptyText = "표시할 데이터가 없습니다.") {
        const table = document.querySelector("#" + section + " table");
        const body = table.tBodies[0];
        const rows = document.createDocumentFragment();
        for (const item of items) {
            const row = document.createElement("tr");
            row.append(...tableCells[section](item));
            rows.append(row);
        }
        if (!items.length) {
            const row = document.createElement("tr");
            const cell = textCell(emptyText, "empty");
            cell.colSpan = table.tHead.rows[0].cells.length;
            row.append(cell);
            rows.append(row);
        }
        body.replaceChildren(rows);
    }

    function renderPage(section, page) {
        const panel = document.getElementById(section);
        panel.querySelector("[data-total]").textContent = page ? "총 " + numeric(page.total) + "건" : "";
        panel.querySelector("[data-page]").textContent = page ? page.page + " / " + page.pages : unavailable;
        panel.querySelector('[data-step="-1"]').disabled = !page || page.page <= 1;
        panel.querySelector('[data-step="1"]').disabled = !page || page.page >= page.pages;
        if (page) pageNumbers[section] = page.page;
    }

    function setConnection(element, state, text) {
        element.dataset.state = state;
        element.textContent = text;
    }

    function renderSnapshot(snapshot) {
        setConnection(serverBadge, "ok", "서버 연결 정상");
        setConnection(databaseBadge, "ok", "DB 연결 정상");
        for (const cell of metricCells) cell.textContent = numeric(snapshot.counts[cell.dataset.metric]);
        renderTable("measurements", snapshot.measurements);
        for (const section of pagerSections) {
            renderTable(section, snapshot[section].items);
            renderPage(section, snapshot[section]);
        }
        const now = new Date();
        updated.dateTime = now.toISOString();
        updated.textContent = "최근 갱신 " + time.format(now);
        notice.hidden = true;
        hasSnapshot = true;
    }

    function showFailure(message, serverReached, databaseFailed, clear = false) {
        setConnection(serverBadge, serverReached ? "ok" : "error", serverReached ? "서버 연결 정상" : "서버 연결 실패");
        setConnection(databaseBadge, databaseFailed ? "error" : "unknown", databaseFailed ? "DB 조회 실패" : "DB 연결 확인 불가");
        if (clear || !hasSnapshot) {
            for (const cell of metricCells) cell.textContent = unavailable;
            renderTable("measurements", [], "데이터를 조회할 수 없습니다.");
            for (const section of pagerSections) {
                renderTable(section, [], "데이터를 조회할 수 없습니다.");
                renderPage(section, null);
            }
            updated.removeAttribute("datetime");
            updated.textContent = "갱신 대기 중";
            hasSnapshot = false;
        }
        notice.textContent = message + (hasSnapshot ? " 마지막 성공 데이터를 표시합니다." : "");
        notice.hidden = false;
    }

    async function refresh(pages = pageNumbers, replacePending = false) {
        if (activeRequest && !replacePending) return;
        activeRequest?.abort();
        const controller = new AbortController();
        activeRequest = controller;
        refreshButton.setAttribute("aria-busy", "true");
        try {
            const url = new URL(document.body.dataset.api, window.location.href);
            for (const section of pagerSections) url.searchParams.set(section, pages[section]);
            const response = await fetch(url, {
                credentials: "same-origin", cache: "no-store", signal: controller.signal,
            });
            const snapshot = await response.json().catch(() => null);
            if (controller.signal.aborted) return;
            if (!response.ok || !snapshot) {
                showFailure(snapshot?.error ?? "대시보드 응답을 확인할 수 없습니다.", true,
                    snapshot?.database === "error", response.status === 401 || !snapshot?.server);
                return;
            }
            renderSnapshot(snapshot);
        } catch {
            if (!controller.signal.aborted) showFailure("서버에 연결할 수 없습니다. 잠시 후 다시 시도하세요.", false, false);
        } finally {
            if (activeRequest === controller) {
                activeRequest = null;
                refreshButton.removeAttribute("aria-busy");
            }
        }
    }

    refreshButton.addEventListener("click", () => refresh(pageNumbers, true));
    for (const section of pagerSections) {
        for (const button of document.querySelectorAll("#" + section + " [data-step]")) {
            button.addEventListener("click", () => refresh({
                ...pageNumbers, [section]: pageNumbers[section] + Number(button.dataset.step),
            }, true));
        }
    }

    refresh();
    window.setInterval(refresh, 5000);
})();
