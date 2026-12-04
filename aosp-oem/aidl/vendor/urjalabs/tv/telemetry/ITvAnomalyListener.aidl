package vendor.urjalabs.tv.telemetry;

@VintfStability
oneway interface ITvAnomalyListener {
    void onAnomalyDetected(int rootCauseCode, float anomalyScore, float abrStallRisk5s, int suspectPid);
}
