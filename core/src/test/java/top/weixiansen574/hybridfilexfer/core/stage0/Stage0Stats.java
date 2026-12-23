package top.weixiansen574.hybridfilexfer.core.stage0;

import java.util.Arrays;

/** Dependency-free summary statistics for Stage 0 measurements. */
public final class Stage0Stats {
    private Stage0Stats() { }
    public static final class Summary {
        public final double p05, p50, p95, p99, min, max, mean, cv;
        private Summary(double[] x) {
            Arrays.sort(x); min=x[0]; max=x[x.length-1];
            double sum=0; for(double v:x) sum+=v; mean=sum/x.length;
            double variance=0; for(double v:x) variance+=(v-mean)*(v-mean);
            cv=mean==0 ? 0 : Math.sqrt(variance/x.length)/Math.abs(mean);
            p05=p(x,.05); p50=p(x,.50); p95=p(x,.95); p99=p(x,.99);
        }
        private static double p(double[] x,double f) {
            double r=f*(x.length-1); int a=(int)Math.floor(r), b=(int)Math.ceil(r);
            return x[a]+(x[b]-x[a])*(r-a);
        }
    }
    public static Summary summarize(double[] samples) {
        if(samples==null||samples.length==0) throw new IllegalArgumentException("empty samples");
        for(double v:samples) if(Double.isNaN(v)||Double.isInfinite(v)) throw new IllegalArgumentException("non-finite sample");
        return new Summary(samples.clone());
    }
    public static String toJson(String sha,String jvm,String arch,int cpus,String disk,int warmups,double[] samples) {
        Summary s=summarize(samples); StringBuilder b=new StringBuilder("{");
        field(b,"git_sha",sha).append(','); field(b,"jvm_version",jvm).append(','); field(b,"os_arch",arch);
        b.append(",\"cpu_count\":").append(cpus).append(','); field(b,"disk_type",disk);
        b.append(",\"warmup_runs\":").append(warmups).append(",\"sample_count\":").append(samples.length).append(",\"raw_samples\":[");
        for(int i=0;i<samples.length;i++){if(i>0)b.append(',');b.append(samples[i]);}
        return b.append("],\"p05\":").append(s.p05).append(",\"p50\":").append(s.p50).append(",\"p95\":").append(s.p95).append(",\"p99\":").append(s.p99).append(",\"min\":").append(s.min).append(",\"max\":").append(s.max).append(",\"mean\":").append(s.mean).append(",\"cv\":").append(s.cv).append('}').toString();
    }
    private static StringBuilder field(StringBuilder b,String k,String v) { return b.append('"').append(k).append("\":").append(quote(v)); }
    private static String quote(String s) {
        if(s==null)return "null"; StringBuilder b=new StringBuilder("\"");
        for(int i=0;i<s.length();i++){char c=s.charAt(i); if(c=='"'||c=='\\')b.append('\\'); if(c<32)b.append(String.format("\\u%04x",(int)c)); else b.append(c);}
        return b.append('"').toString();
    }
}
