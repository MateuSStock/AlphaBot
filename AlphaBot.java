import dev.robocode.tankroyale.botapi.*;
import dev.robocode.tankroyale.botapi.events.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * AlphaBot v2 - Robocode Tank Royale (Java)
 *
 * Laço de decisão: Perceber -> Estimar -> Decidir -> Agir.
 *
 *  RADAR     Radar Lock no 1x1; varredura 360 no melee.
 *  MIRA 1x1  GuessFactor: ondas virtuais registram ONDE o inimigo foi em relação ao
 *            ângulo do disparo; o canhão mira no ângulo mais frequente (aprende o
 *            padrão do adversário durante a batalha e entre os rounds).
 *            Enquanto há pouco dado, usa mira circular preditiva.
 *  MIRA melee Mira circular preditiva.
 *  POTÊNCIA  Função da distância, da energia do inimigo e da própria energia.
 *  MOVIM. 1x1 Orbital + Wave Surfing: cada tiro inimigo (queda de energia 0.1~3.0)
 *            vira uma onda; o robô aprende em quais "guess factors" já foi atingido
 *            e escolhe o sentido da órbita com menor perigo.
 *  MOVIM. melee Anti-gravidade (inimigos + paredes) + componente orbital.
 *  PAREDES   Wall smoothing.
 *  ROBUSTEZ  Cada módulo roda protegido: um erro isolado não derruba o robô.
 */
public class AlphaBot extends Bot {

    // ------------------------------------------------------------------ main
    public static void main(String[] args) {
        new AlphaBot().start();
    }

    AlphaBot() {
        super(BotInfo.fromFile("AlphaBot.json"));
    }

    // ------------------------------------------------------------- constantes
    private static final double WALL_MARGIN = 36;
    private static final double WALL_STICK = 150;
    private static final int BINS = 31;

    // ----------------------------------------------------------------- tipos
    private static class Enemy {
        int id;
        double x, y, energy, dir, speed, turnRate;
        int lastSeen = -999;
        int firedTurn = -999;
    }

    /** Onda de bala (nossa ou do inimigo). */
    private static class Wave {
        double sx, sy;        // origem do disparo
        int fireTurn;         // turno em que a bala "nasce"
        double speed;         // velocidade da bala
        double absBearing;    // direção origem -> alvo no momento do disparo
        int dir;              // sentido lateral do alvo (+1 / -1)
        double mea;           // máximo ângulo de escape (graus)
        double weight = 0.3;  // peso do registro (1.0 = tiro real)
        int segD, segL;       // segmentos da mira
        double aimCirc, aimLin;                 // ângulos que cada "arma" escolheu
        double aimGF = Double.NaN;              // (NaN = sem dados suficientes)
    }

    // ----------------------------------------------------------------- estado
    private final Map<Integer, Enemy> enemies = new HashMap<>();
    private final Random rnd = new Random();

    private int orbitDir = 1;
    private int targetId = -1;
    private int lastHitTurn = -999;
    private int lastReact = -999;
    private double idealDist = 320;
    private int nextDistChange = 0;

    // estatísticas (persistem entre os rounds da mesma batalha)
    private double[][][] gunStats = new double[3][3][BINS];
    private double[] gunGlobal = new double[BINS];
    private double[] surfStats = new double[BINS];

    // desempenho (taxa de acerto virtual) de cada arma: 0=circular, 1=GuessFactor, 2=linear
    private final double[] gunHit = new double[3];
    private final double[] gunTot = new double[3];

    private final List<Wave> myWaves = new ArrayList<>();
    private final List<Wave> enemyWaves = new ArrayList<>();

    // ------------------------------------------------------------ laço do bot
    @Override
    public void run() {
        if (getRoundNumber() <= 1) {
            gunStats = new double[3][3][BINS];
            gunGlobal = new double[BINS];
            surfStats = new double[BINS];
            Arrays.fill(gunHit, 0);
            Arrays.fill(gunTot, 0);
        }
        enemies.clear();
        myWaves.clear();
        enemyWaves.clear();
        targetId = -1;
        lastHitTurn = -999;
        lastReact = -999;
        nextDistChange = 0;
        orbitDir = rnd.nextBoolean() ? 1 : -1;

        setAdjustGunForBodyTurn(true);
        setAdjustRadarForBodyTurn(true);
        setAdjustRadarForGunTurn(true);

        while (isRunning()) {
            Enemy target = null;
            try { target = chooseTarget(); } catch (RuntimeException ex) { /* segue */ }
            try { doRadar(target); } catch (RuntimeException ex) { setTurnRadarLeft(360); }
            try { doMovement(target); } catch (RuntimeException ex) { setForward(50); }
            try { doGun(target); } catch (RuntimeException ex) { /* segue */ }
            go();
        }
    }

    // ----------------------------------------------------------------- eventos
    @Override
    public void onScannedBot(ScannedBotEvent e) {
        try {
            int turn = getTurnNumber();
            Enemy en = enemies.get(e.getScannedBotId());
            if (en == null) {
                en = new Enemy();
                en.id = e.getScannedBotId();
                enemies.put(en.id, en);
            } else {
                int dt = turn - en.lastSeen;
                if (dt >= 1 && dt <= 3) {
                    double tr = norm(e.getDirection() - en.dir) / dt;
                    en.turnRate = Math.max(-10, Math.min(10, tr));
                    double drop = en.energy - e.getEnergy();
                    if (drop >= 0.099 && drop <= 3.001 && turn - lastHitTurn > 1) {
                        en.firedTurn = turn;
                        if (getEnemyCount() == 1) {
                            addEnemyWave(e.getX(), e.getY(), drop, turn);
                        }
                    }
                } else {
                    en.turnRate = 0;
                }
            }
            en.x = e.getX();
            en.y = e.getY();
            en.energy = e.getEnergy();
            en.dir = e.getDirection();
            en.speed = e.getSpeed();
            en.lastSeen = turn;
        } catch (RuntimeException ex) {
            // ignora
        }
    }

    @Override
    public void onBulletHit(BulletHitBotEvent e) {
        int turn = getTurnNumber();
        lastHitTurn = turn;
        Enemy v = enemies.get(e.getVictimId());
        if (v != null && v.firedTurn == turn) {
            v.firedTurn = -999;
        }
        // a queda de energia foi por causa do NOSSO tiro, não um tiro inimigo
        Iterator<Wave> it = enemyWaves.iterator();
        while (it.hasNext()) {
            if (it.next().fireTurn == turn) it.remove();
        }
    }

    @Override
    public void onBotDeath(BotDeathEvent e) {
        enemies.remove(e.getVictimId());
        if (targetId == e.getVictimId()) targetId = -1;
    }

    @Override
    public void onHitWall(HitWallEvent e) {
        orbitDir = -orbitDir;
    }

    @Override
    public void onHitBot(HitBotEvent e) {
        orbitDir = -orbitDir;
    }

    @Override
    public void onHitByBullet(HitByBulletEvent e) {
        try {
            int turn = getTurnNumber();
            double sp = 20 - 3 * e.getBullet().getPower();
            Wave best = null;
            double bestErr = Double.MAX_VALUE;
            for (Wave w : enemyWaves) {
                if (Math.abs(w.speed - sp) > 0.35) continue;
                double err = Math.abs(w.speed * (turn - w.fireTurn) - dist(w.sx, w.sy, getX(), getY()));
                if (err < bestErr) {
                    bestErr = err;
                    best = w;
                }
            }
            if (best != null && bestErr < 70) {
                recordGF(surfStats, best, getX(), getY(), 1.0, 0.95);
                enemyWaves.remove(best);
            } else if (rnd.nextDouble() < 0.4) {
                orbitDir = -orbitDir;
            }
        } catch (RuntimeException ex) {
            // ignora
        }
    }

    // ------------------------------------------------------------------ alvo
    private double score(Enemy en) {
        double d = dist(getX(), getY(), en.x, en.y);
        return d * (0.6 + 0.4 * Math.min(en.energy, 100) / 100.0);
    }

    private Enemy chooseTarget() {
        int turn = getTurnNumber();
        Enemy cur = enemies.get(targetId);
        Enemy best = null;
        double bestS = Double.MAX_VALUE;
        for (Enemy en : enemies.values()) {
            if (turn - en.lastSeen > 40) continue;
            double s = score(en);
            if (s < bestS) {
                bestS = s;
                best = en;
            }
        }
        if (cur != null && best != null && best != cur && turn - cur.lastSeen <= 40) {
            if (bestS > 0.7 * score(cur)) best = cur;
        }
        if (best != null) targetId = best.id;
        return best;
    }

    // ----------------------------------------------------------------- radar
    private void doRadar(Enemy t) {
        int turn = getTurnNumber();
        if (getEnemyCount() == 1 && t != null && turn - t.lastSeen <= 2) {
            double rb = norm(angleTo(t.x, t.y) - getRadarDirection());
            setTurnRadarLeft(rb + (rb >= 0 ? 22 : -22));
        } else {
            setTurnRadarLeft(360);
        }
    }

    // ------------------------------------------------------------- movimento
    private void doMovement(Enemy t) {
        int turn = getTurnNumber();
        double w = getArenaWidth();
        double h = getArenaHeight();

        if (turn >= nextDistChange) {
            idealDist = 270 + rnd.nextInt(130);
            nextDistChange = turn + 40 + rnd.nextInt(60);
        }

        if (t == null) {
            driveTo(angleTo(w / 2, h / 2));
            return;
        }

        if (t.firedTurn > lastReact) {
            lastReact = t.firedTurn;
            if (rnd.nextDouble() < 0.60) orbitDir = -orbitDir;
        } else if (rnd.nextDouble() < 0.010) {
            orbitDir = -orbitDir;
        }

        if (getEnemyCount() > 1) {
            moveMelee(t);
        } else {
            try { surfDecide(); } catch (RuntimeException ex) { /* usa só a órbita */ }
            moveOrbit(t);
        }
    }

    /** Ângulo de órbita (tangente com correção de distância) ao redor de (sx, sy). */
    private double orbitHeading(double x, double y, double sx, double sy, int d) {
        double dd = dist(x, y, sx, sy);
        double adj = Math.max(-30, Math.min(30, (dd - idealDist) * 0.25));
        return angle(x, y, sx, sy) + d * (90 - adj);
    }

    private void moveOrbit(Enemy t) {
        driveTo(orbitHeading(getX(), getY(), t.x, t.y, orbitDir));
    }

    private void moveMelee(Enemy near) {
        int turn = getTurnNumber();
        double w = getArenaWidth();
        double h = getArenaHeight();
        double fx = 0, fy = 0;

        for (Enemy en : enemies.values()) {
            if (turn - en.lastSeen > 40) continue;
            double d = Math.max(30, dist(getX(), getY(), en.x, en.y));
            double f = 120000.0 / (d * d);
            double a = Math.toRadians(angleTo(en.x, en.y) + 180);
            fx += Math.cos(a) * f;
            fy += Math.sin(a) * f;
        }

        double lx = Math.max(getX(), 20);
        double rx = Math.max(w - getX(), 20);
        double by = Math.max(getY(), 20);
        double ty = Math.max(h - getY(), 20);
        fx += 50000.0 / (lx * lx) - 50000.0 / (rx * rx);
        fy += 50000.0 / (by * by) - 50000.0 / (ty * ty);

        double ta = Math.toRadians(angleTo(near.x, near.y) + 90 * orbitDir);
        fx += Math.cos(ta) * 2.0;
        fy += Math.sin(ta) * 2.0;

        driveTo(Math.toDegrees(Math.atan2(fy, fx)));
    }

    private void driveTo(double angle) {
        angle = smoothWalls(getX(), getY(), angle);
        double turn = norm(angle - getDirection());
        double dir = 1;
        if (Math.abs(turn) > 90) {
            turn = norm(turn + 180);
            dir = -1;
        }
        setTurnLeft(turn);
        setForward(dir * 100);
    }

    private double smoothWalls(double x, double y, double angle) {
        double w = getArenaWidth();
        double h = getArenaHeight();
        double sign = norm(angle(x, y, w / 2, h / 2) - angle) >= 0 ? 1 : -1;
        for (int i = 0; i < 70; i++) {
            double nx = x + Math.cos(Math.toRadians(angle)) * WALL_STICK;
            double ny = y + Math.sin(Math.toRadians(angle)) * WALL_STICK;
            if (nx > WALL_MARGIN && nx < w - WALL_MARGIN && ny > WALL_MARGIN && ny < h - WALL_MARGIN) {
                break;
            }
            angle += sign * 4;
        }
        return norm(angle);
    }

    // ------------------------------------------------------ Wave Surfing (1x1)
    private void addEnemyWave(double sx, double sy, double power, int turn) {
        Wave w = new Wave();
        w.sx = sx;
        w.sy = sy;
        w.fireTurn = turn;
        w.speed = 20 - 3 * power;
        w.absBearing = angle(sx, sy, getX(), getY());
        double lat = getSpeed() * Math.sin(Math.toRadians(getDirection() - w.absBearing));
        w.dir = lat >= 0 ? 1 : -1;
        w.mea = Math.toDegrees(Math.asin(Math.min(1.0, 8.0 / w.speed)));
        enemyWaves.add(w);
        if (enemyWaves.size() > 20) enemyWaves.remove(0);
    }

    private void surfDecide() {
        int turn = getTurnNumber();
        double mx = getX(), my = getY();

        Iterator<Wave> it = enemyWaves.iterator();
        while (it.hasNext()) {
            Wave w = it.next();
            double r = w.speed * (turn - w.fireTurn);
            if (r > dist(w.sx, w.sy, mx, my) + 25) it.remove();
        }

        Wave target = null;
        double bestT = Double.MAX_VALUE;
        for (Wave w : enemyWaves) {
            double gap = dist(w.sx, w.sy, mx, my) - w.speed * (turn - w.fireTurn);
            double tt = gap / w.speed;
            if (tt > 0.5 && tt < bestT) {
                bestT = tt;
                target = w;
            }
        }
        if (target == null) return;

        double dCur = simulateDanger(target, orbitDir);
        double dOth = simulateDanger(target, -orbitDir);
        if (dOth < dCur * 0.8 - 0.02) {
            orbitDir = -orbitDir;
        }
    }

    /** Simula andar na órbita 'd' até a onda chegar e devolve o perigo da posição final. */
    private double simulateDanger(Wave w, int d) {
        int turn = getTurnNumber();
        double aw = getArenaWidth();
        double ah = getArenaHeight();
        double x = getX(), y = getY(), hd = getDirection(), v = getSpeed();

        for (int i = 1; i <= 120; i++) {
            double ang = smoothWalls(x, y, orbitHeading(x, y, w.sx, w.sy, d));
            double turnAng = norm(ang - hd);
            double target = 8;
            if (Math.abs(turnAng) > 90) {
                turnAng = norm(turnAng + 180);
                target = -8;
            }
            double maxTurn = 10 - 0.75 * Math.abs(v);
            hd += Math.max(-maxTurn, Math.min(maxTurn, turnAng));
            if (v < target) v = Math.min(target, v + (v < 0 ? 2 : 1));
            else if (v > target) v = Math.max(target, v - (v > 0 ? 2 : 1));
            x += Math.cos(Math.toRadians(hd)) * v;
            y += Math.sin(Math.toRadians(hd)) * v;
            x = Math.max(18, Math.min(aw - 18, x));
            y = Math.max(18, Math.min(ah - 18, y));
            if (w.speed * (turn + i - w.fireTurn) >= dist(w.sx, w.sy, x, y)) break;
        }
        return dangerAt(w, x, y);
    }

    private double dangerAt(Wave w, double x, double y) {
        return surfStats[gfBin(w, x, y)];
    }

    // ----------------------------------------------------------------- canhão
    private void doGun(Enemy t) {
        if (t == null) return;
        int turn = getTurnNumber();
        boolean duel = getEnemyCount() == 1;
        int maxStale = duel ? 3 : 12;
        if (turn - t.lastSeen > maxStale) return;

        double d = dist(getX(), getY(), t.x, t.y);
        double power = choosePower(t, d);
        double bulletSpeed = 20 - 3 * power;
        boolean fresh = (turn == t.lastSeen);

        Wave wave = null;
        double aim;
        double[] cp = predict(t, bulletSpeed, true);

        if (duel && fresh) {
            processMyWaves(t);
            wave = newGunWave(t, d, bulletSpeed);
            wave.aimCirc = angleTo(cp[0], cp[1]);
            double[] lp = predict(t, bulletSpeed, false);
            wave.aimLin = angleTo(lp[0], lp[1]);
            double[] buf = chooseBuffer(wave);
            if (buf != null) {
                wave.aimGF = wave.absBearing + wave.dir * bestGF(buf) * wave.mea;
            }
            int g = chooseGun(wave);
            aim = (g == 1) ? wave.aimGF : (g == 2 ? wave.aimLin : wave.aimCirc);
        } else {
            aim = angleTo(cp[0], cp[1]);
        }

        double gunTurn = norm(aim - getGunDirection());
        setTurnGunLeft(gunTurn);

        double tol = Math.max(1.5, Math.min(10, Math.toDegrees(Math.atan(16.0 / Math.max(d, 1)))));
        if (getGunHeat() == 0 && Math.abs(gunTurn) <= tol && getEnergy() > power + 0.1) {
            setFire(power);
            if (wave != null) wave.weight = 1.0;
        }
    }

    private Wave newGunWave(Enemy t, double d, double bulletSpeed) {
        Wave w = new Wave();
        w.sx = getX();
        w.sy = getY();
        w.fireTurn = getTurnNumber() + 1;
        w.speed = bulletSpeed;
        w.absBearing = angleTo(t.x, t.y);
        double lat = t.speed * Math.sin(Math.toRadians(t.dir - w.absBearing));
        w.dir = lat >= 0 ? 1 : -1;
        w.mea = Math.toDegrees(Math.asin(Math.min(1.0, 8.0 / bulletSpeed)));
        w.segD = d < 250 ? 0 : (d < 400 ? 1 : 2);
        double al = Math.abs(lat);
        w.segL = al < 1 ? 0 : (al < 5 ? 1 : 2);
        myWaves.add(w);
        if (myWaves.size() > 150) myWaves.remove(0);
        return w;
    }

    /** Ondas que já passaram pelo inimigo viram dados de treino da mira. */
    private void processMyWaves(Enemy t) {
        int turn = getTurnNumber();
        Iterator<Wave> it = myWaves.iterator();
        while (it.hasNext()) {
            Wave w = it.next();
            double r = w.speed * (turn - w.fireTurn);
            double dd = dist(w.sx, w.sy, t.x, t.y);
            if (r >= dd) {
                scoreGuns(w, t.x, t.y, dd);
                recordGF(gunStats[w.segD][w.segL], w, t.x, t.y, w.weight, 0.9995);
                recordGF(gunGlobal, w, t.x, t.y, w.weight, 0.9995);
                it.remove();
            } else if (r > dd + 250) {
                it.remove();
            }
        }
    }

    /** Cada arma "atira" virtualmente em toda onda; guarda quem teria acertado. */
    private void scoreGuns(Wave w, double tx, double ty, double dd) {
        double actual = angle(w.sx, w.sy, tx, ty);
        double half = Math.toDegrees(Math.atan(18.0 / Math.max(dd, 1)));
        double[] aims = {w.aimCirc, w.aimGF, w.aimLin};
        for (int g = 0; g < 3; g++) {
            if (Double.isNaN(aims[g])) continue;
            gunTot[g] = gunTot[g] * 0.997 + 1;
            gunHit[g] = gunHit[g] * 0.997 + (Math.abs(norm(aims[g] - actual)) <= half ? 1 : 0);
        }
    }

    /** Escolhe a arma com melhor taxa de acerto recente (padrão: circular). */
    private int chooseGun(Wave w) {
        int best = 0;
        double bestRate = gunTot[0] >= 8 ? gunHit[0] / gunTot[0] : 0;
        for (int g = 1; g < 3; g++) {
            if (g == 1 && Double.isNaN(w.aimGF)) continue;
            if (gunTot[g] < 8) continue;
            double rate = gunHit[g] / gunTot[g];
            if (rate > bestRate + 0.01) {
                bestRate = rate;
                best = g;
            }
        }
        return best;
    }

    private double[] chooseBuffer(Wave w) {
        double[] seg = gunStats[w.segD][w.segL];
        if (sum(seg) >= 6) return seg;
        if (sum(gunGlobal) >= 3) return gunGlobal;
        return null;
    }

    private static double sum(double[] a) {
        double s = 0;
        for (double v : a) s += v;
        return s;
    }

    private static double bestGF(double[] buf) {
        int best = BINS / 2;
        for (int i = 0; i < BINS; i++) {
            if (buf[i] > buf[best] + 1e-9) best = i;
        }
        return best / (double) (BINS - 1) * 2 - 1;
    }

    private int gfBin(Wave w, double x, double y) {
        double off = norm(angle(w.sx, w.sy, x, y) - w.absBearing);
        double gf = Math.max(-1, Math.min(1, off / w.mea * w.dir));
        return (int) Math.round((gf + 1) / 2 * (BINS - 1));
    }

    private void recordGF(double[] buf, Wave w, double x, double y, double weight, double decay) {
        int bin = gfBin(w, x, y);
        for (int i = 0; i < BINS; i++) {
            buf[i] = buf[i] * decay + weight * Math.exp(-0.5 * (i - bin) * (i - bin) / 2.25);
        }
    }

    /** Mira circular: simula o inimigo até a bala (velocidade 20-3P) alcançá-lo. */
    private double[] predict(Enemy t, double bulletSpeed, boolean useTurn) {
        double w = getArenaWidth();
        double h = getArenaHeight();
        double rate = useTurn ? t.turnRate : 0;
        double px = t.x, py = t.y, hd = t.dir;
        int pre = getTurnNumber() - t.lastSeen + 1;
        for (int i = 0; i < pre; i++) {
            hd += rate;
            px += Math.cos(Math.toRadians(hd)) * t.speed;
            py += Math.sin(Math.toRadians(hd)) * t.speed;
            px = Math.max(18, Math.min(w - 18, px));
            py = Math.max(18, Math.min(h - 18, py));
        }
        for (int k = 1; k <= 120; k++) {
            hd += rate;
            px += Math.cos(Math.toRadians(hd)) * t.speed;
            py += Math.sin(Math.toRadians(hd)) * t.speed;
            px = Math.max(18, Math.min(w - 18, px));
            py = Math.max(18, Math.min(h - 18, py));
            if (dist(getX(), getY(), px, py) <= bulletSpeed * k) break;
        }
        return new double[]{px, py};
    }

    private double choosePower(Enemy t, double d) {
        double p = Math.min(3.0, 600.0 / Math.max(d, 1));
        if (Math.abs(t.speed) < 0.5) p = 3.0;           // alvo parado: tiro forte acerta
        double e = t.energy;
        double kill = (e <= 4) ? e / 4.0 : (e + 2.0) / 6.0;
        p = Math.min(p, kill + 0.1);
        double my = getEnergy();
        if (my < 20) p = Math.min(p, 1.5);
        if (my < 8) p = Math.min(p, 0.7);
        return Math.max(0.1, Math.min(3.0, p));
    }

    // ---------------------------------------------------------------- helpers
    private static double norm(double a) {
        a %= 360;
        if (a >= 180) a -= 360;
        if (a < -180) a += 360;
        return a;
    }

    private static double angle(double x1, double y1, double x2, double y2) {
        return Math.toDegrees(Math.atan2(y2 - y1, x2 - x1));
    }

    private double angleTo(double x, double y) {
        return angle(getX(), getY(), x, y);
    }

    private static double dist(double x1, double y1, double x2, double y2) {
        return Math.hypot(x2 - x1, y2 - y1);
    }
}
