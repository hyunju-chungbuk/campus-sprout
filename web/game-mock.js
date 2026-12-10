/* Shared demo state for ?mock. Android always uses its configured server. */
(() => {
  if (window.Android || !new URLSearchParams(location.search).has("mock")) return;

  const storageKey = "campus-game-mock";
  const growthByGrade = { basic: 10, advanced: 20, premium: 30 };
  const sensors = ["sensor 03", "sensor 07", "sensor 18", "sensor 21", "sensor 30"];
  const fresh = () => ({
    growth: 0, lastWater: null, environment: { temperature: "normal", co2: "normal" },
    nutrients: { basic: 0, advanced: 0, premium: 0 }, mission: null, collecting: false,
  });
  let game = fresh();
  try { game = JSON.parse(sessionStorage.getItem(storageKey)) || game; } catch (e) {}
  function save() {
    try { sessionStorage.setItem(storageKey, JSON.stringify(game)); } catch (e) {}
  }
  function fail(status, message) { throw Object.assign(new Error(message), { status }); }
  const stage = () => game.growth < 30 ? "sprout" : game.growth < 80 ? "growing" : "flowering";
  const date = new Intl.DateTimeFormat("en-CA", { timeZone: "Asia/Seoul", dateStyle: "short" });
  const today = () => date.format(new Date());
  const waterAvailable = () => game.lastWater !== today();
  const newMission = sequence => ({
    missionId: "mock-" + sequence, sensorIds: [], distinctCount: 0, goal: 5,
    state: "collecting", averageDistanceMeters: null, reward: null,
  });
  const copy = value => JSON.parse(JSON.stringify(value));

  async function api(path, method = "GET", body) {
    if (method === "GET" && path === "/game/state") return {
      growth: game.growth, stage: stage(), environment: copy(game.environment),
      nutrients: copy(game.nutrients), waterAvailable: waterAvailable(),
    };
    if (method === "GET" && path === "/mission/current") {
      if (!game.mission) fail(404, "현재 미션이 없습니다.");
      return copy(game.mission);
    }
    if (method === "POST" && path === "/game/water") {
      if (!waterAvailable()) fail(409, "오늘은 이미 물을 주었습니다.");
      game.growth = Math.min(game.growth + 1, game.growth < 80 ? 79 : 100);
      game.lastWater = today();
      save();
      return { growth: game.growth, stage: stage(), waterAvailable: false };
    }
    if (method === "POST" && path === "/game/nutrients") {
      const grade = body?.grade;
      if (!Object.hasOwn(growthByGrade, grade)) fail(400, "허용되지 않은 영양제 등급입니다.");
      if (!game.nutrients[grade]) fail(409, "선택한 영양제가 부족합니다.");
      game.nutrients[grade]--;
      game.growth = Math.min(100, game.growth + growthByGrade[grade]);
      save();
      return { growth: game.growth, stage: stage(), grade, remaining: game.nutrients[grade] };
    }
    if (method === "POST" && path === "/mission/next") {
      if (!game.mission) fail(404, "현재 미션이 없습니다.");
      if (game.collecting || game.mission.state !== "completed") fail(409, "수집을 종료하고 미션을 완료해 주세요.");
      const sequence = Number(game.mission.missionId.split("-")[1]) + 1;
      game.mission = newMission(sequence);
      save();
      return { missionId: game.mission.missionId, distinctCount: 0, goal: 5, state: "collecting" };
    }
    fail(404, "데모 요청을 찾을 수 없습니다.");
  }

  window.gameMock = {
    api, sensors,
    isCollecting: () => game.collecting,
    startCollection() {
      if (!game.mission) game.mission = newMission(1);
      game.collecting = true;
      save();
    },
    addSensor(sensorId) {
      const mission = game.mission;
      if (!game.collecting || mission.state !== "collecting" || mission.sensorIds.includes(sensorId)) return false;
      mission.sensorIds.push(sensorId);
      mission.distinctCount = mission.sensorIds.length;
      // Demo readings are always in the normal temperature and low CO₂ categories.
      game.environment = { temperature: "normal", co2: "low" };
      save();
      return true;
    },
    stopCollection() {
      if (!game.collecting) return false;
      game.collecting = false;
      const mission = game.mission;
      const completed = mission.state === "collecting" && mission.distinctCount === mission.goal;
      if (completed) {
        // The five demo sensors form one example selection with an 85 m mean.
        mission.state = "completed";
        mission.averageDistanceMeters = 85;
        mission.reward = { grade: "advanced", quantity: 1 };
        game.nutrients.advanced++;
      }
      save();
      return completed;
    },
  };
})();
