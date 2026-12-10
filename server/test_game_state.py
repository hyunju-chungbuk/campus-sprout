import sqlite3
import unittest

from game_state import GameStateError, ensure_game_state, stage_for_growth, use_nutrient, water_plant


class GameStateLogicTest(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(":memory:")
        self.addCleanup(self.db.close)
        self.db.executescript(
            """CREATE TABLE users (client_id TEXT PRIMARY KEY);
               CREATE TABLE game_states (
                   client_id TEXT PRIMARY KEY, growth INTEGER NOT NULL, stage TEXT NOT NULL,
                   temperature_state TEXT NOT NULL, co2_state TEXT NOT NULL,
                   environment_updated_at TEXT, last_water_date TEXT
               );
               CREATE TABLE nutrient_inventory (
                   client_id TEXT NOT NULL, grade TEXT NOT NULL, quantity INTEGER NOT NULL,
                   PRIMARY KEY (client_id, grade)
               );
               INSERT INTO users VALUES ('client-a');"""
        )
        ensure_game_state(self.db)

    def state(self):
        return self.db.execute(
            "SELECT growth, stage, last_water_date FROM game_states WHERE client_id = 'client-a'"
        ).fetchone()

    def inventory(self, grade):
        return self.db.execute(
            "SELECT quantity FROM nutrient_inventory WHERE client_id = 'client-a' AND grade = ?",
            (grade,),
        ).fetchone()[0]

    def set_growth(self, growth, stage=None, watered=None):
        self.db.execute(
            "UPDATE game_states SET growth = ?, stage = ?, last_water_date = ? WHERE client_id = 'client-a'",
            (growth, stage or stage_for_growth(growth), watered),
        )

    def add_nutrient(self, grade, quantity=1):
        self.db.execute(
            "UPDATE nutrient_inventory SET quantity = ? WHERE client_id = 'client-a' AND grade = ?",
            (quantity, grade),
        )

    def test_stage_boundaries(self):
        self.assertEqual([stage_for_growth(value) for value in (0, 29, 30, 79, 80, 100)],
                         ["sprout", "sprout", "growing", "growing", "flowering", "flowering"])

    def test_water_increments_once_and_caps_before_flowering(self):
        self.set_growth(78)
        self.assertEqual(water_plant(self.db, "client-a", today="2026-11-30"),
                         {"growth": 79, "stage": "growing", "waterAvailable": False})
        with self.assertRaises(GameStateError) as error:
            water_plant(self.db, "client-a", today="2026-11-30")
        self.assertEqual(error.exception.status_code, 409)

    def test_inconsistent_stage_at_79_is_reconciled_without_flowering(self):
        self.set_growth(79, stage="flowering")
        result = water_plant(self.db, "client-a", today="2026-11-30")
        self.assertEqual(result, {"growth": 79, "stage": "growing", "waterAvailable": False})
        self.assertEqual(self.state(), (79, "growing", "2026-11-30"))

    def test_inconsistent_stage_at_80_is_reconciled_without_decreasing_growth(self):
        self.set_growth(80, stage="growing")
        result = water_plant(self.db, "client-a", today="2026-11-30")
        self.assertEqual(result, {"growth": 81, "stage": "flowering", "waterAvailable": False})
        self.assertEqual(self.state(), (81, "flowering", "2026-11-30"))

    def test_water_resets_on_new_date_and_advances_sprout_to_growing(self):
        self.set_growth(29, watered="2026-11-29")
        result = water_plant(self.db, "client-a", today="2026-11-30")
        self.assertEqual(result, {"growth": 30, "stage": "growing", "waterAvailable": False})

    def test_water_at_growth_maximum_does_not_exceed_100(self):
        self.set_growth(100, "flowering")
        result = water_plant(self.db, "client-a", today="2026-11-30")
        self.assertEqual(result, {"growth": 100, "stage": "flowering", "waterAvailable": False})

    def test_invalid_growth_is_rejected_without_decreasing_or_watering(self):
        self.set_growth(101, stage="flowering")
        before = self.state()
        with self.assertRaises(GameStateError) as error:
            water_plant(self.db, "client-a", today="2026-11-30")
        self.assertEqual(error.exception.status_code, 503)
        self.assertEqual(self.state(), before)

    def test_each_nutrient_consumes_one_and_applies_growth(self):
        for grade, increment in (("basic", 10), ("advanced", 20), ("premium", 30)):
            with self.subTest(grade=grade):
                self.set_growth(20)
                self.add_nutrient(grade, 2)
                growth = min(20 + increment, 100)
                self.assertEqual(use_nutrient(self.db, "client-a", grade),
                                 {"growth": growth, "stage": stage_for_growth(growth),
                                  "grade": grade, "remaining": 1})
                self.assertEqual(self.inventory(grade), 1)

    def test_nutrient_can_advance_to_flowering_and_caps_at_100(self):
        self.set_growth(79)
        self.add_nutrient("basic", 1)
        self.assertEqual(use_nutrient(self.db, "client-a", "basic"),
                         {"growth": 89, "stage": "flowering", "grade": "basic", "remaining": 0})
        self.set_growth(95, "flowering")
        self.add_nutrient("premium", 1)
        self.assertEqual(use_nutrient(self.db, "client-a", "premium"),
                         {"growth": 100, "stage": "flowering", "grade": "premium", "remaining": 0})

    def test_insufficient_inventory_does_not_change_growth(self):
        self.set_growth(40)
        before = self.state()
        with self.assertRaises(GameStateError) as error:
            use_nutrient(self.db, "client-a", "basic")
        self.assertEqual(error.exception.status_code, 409)
        self.assertEqual(self.state(), before)

    def test_missing_state_and_unknown_grade_are_rejected(self):
        with self.assertRaises(GameStateError) as missing:
            water_plant(self.db, "missing", today="2026-11-30")
        self.assertEqual(missing.exception.status_code, 404)
        with self.assertRaises(GameStateError) as invalid:
            use_nutrient(self.db, "client-a", "unknown")
        self.assertEqual(invalid.exception.status_code, 400)


if __name__ == "__main__":
    unittest.main()
