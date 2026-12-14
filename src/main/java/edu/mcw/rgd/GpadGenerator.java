package edu.mcw.rgd;

import edu.mcw.rgd.datamodel.Gene;
import edu.mcw.rgd.process.CounterPool;
import edu.mcw.rgd.process.Utils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.BufferedWriter;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Writes the RGD GO annotations exported to the GAF file (gene_association.rgd) in GPAD 2.0 format.
 * <p>
 * Spec: https://github.com/geneontology/go-annotation/blob/master/specs/gpad-gpi-2-0.md
 * <ul>
 * <li>GPAD objects must be described in the GPI file (rgd.gpi): annotations to genes not exported to the GPI are excluded</li>
 * <li>the GPI file is gene-centric: GAF gene product form ids (col 17) cannot be represented, the annotation is made to the gene</li>
 * <li>GAF qualifiers and annotation extension relations are converted to relation ids (RO, BFO, GOREL)</li>
 * <li>GO evidence codes are converted to ECO ids</li>
 * </ul>
 */
public class GpadGenerator {

    private String outputFile;
    private Map<String,String> ecoIds;      // GO evidence code -> ECO id
    private Map<String,String> relationIds; // GAF qualifier or annotation extension relation -> relation id

    private final Logger logGpad = LogManager.getLogger("gpad");

    // relational expression in a GAF annotation extension, f.e. 'part_of(UBERON:0002421)'
    private static final Pattern EXTENSION_EXPR = Pattern.compile("([a-z_]+)\\((.+)\\)");

    /**
     * @param annotations RGD annotations exported to the GAF file, in GAF order
     */
    public void run( Collection<GoAnnotation> annotations, DAO dao, Logger log ) throws Exception {

        CounterPool counters = new CounterPool();
        Map<String,Boolean> objectInGpi = new HashMap<>();
        // keeps the GAF order; collapses GAF lines that become identical once GAF-only columns are dropped
        Set<String> lines = new LinkedHashSet<>();

        logGpad.info("REASON\tRGD_ID\tSYMBOL\tTERM_ACC\tEVIDENCE\tDETAILS");

        for( GoAnnotation a: annotations ) {
            String line = buildLine(a, dao, objectInGpi, counters);
            if( line!=null && !lines.add(line) ) {
                counters.increment("duplicates");
            }
        }

        try( BufferedWriter out = Utils.openWriter(getOutputFile()) ) {
            out.write("!gpad-version: 2.0\n");
            out.write("!generated-by: RGD\n");
            out.write("!date-generated: " + new SimpleDateFormat("yyyy-MM-dd").format(new Date()) + "\n");
            for( String line: lines ) {
                out.write(line);
            }
        }

        log.info("GPAD file " + getOutputFile() + ": data lines written: " + Utils.formatThousands(lines.size()));
        logCount(log, counters, "notInGpi", "annotations excluded: gene not exported to the GPI file (see logs/gpad.log)");
        logCount(log, counters, "unknownQualifier", "annotations excluded: qualifier without a relation id (see logs/gpad.log)");
        logCount(log, counters, "unknownEvidence", "annotations excluded: evidence code without an ECO id (see logs/gpad.log)");
        logCount(log, counters, "geneProductFormDropped", "gene product form ids dropped (GPI is gene-centric, annotation made to the gene)");
        logCount(log, counters, "duplicates", "lines collapsed: identical once GAF-only columns are dropped");
        logCount(log, counters, "extensionDropped", "annotation extensions dropped: relation without a relation id (see logs/gpad.log)");
    }

    String buildLine( GoAnnotation a, DAO dao, Map<String,Boolean> objectInGpi, CounterPool counters ) throws Exception {

        // col 1: DB_Object_ID -- must be described in the GPI file
        Boolean inGpi = objectInGpi.get(a.getObjectId());
        if( inGpi==null ) {
            // same test as in GpiGenerator
            Gene gene = dao.getGene(Integer.parseInt(a.getObjectId()));
            inGpi = SO_Utils.getCompatibleSoType(gene, dao)!=null;
            objectInGpi.put(a.getObjectId(), inGpi);
        }
        if( !inGpi ) {
            counters.increment("notInGpi");
            logExcluded("NOT_IN_GPI", a, "");
            return null;
        }

        // col 2: Negation, col 3: Relation
        String qualifier = Utils.defaultString(a.getQualifier());
        String negation = "";
        if( qualifier.startsWith("NOT|") ) {
            negation = "NOT";
            qualifier = qualifier.substring(4);
        }
        String relationId = getRelationIds().get(qualifier);
        if( relationId==null ) {
            counters.increment("unknownQualifier");
            logExcluded("UNKNOWN_QUALIFIER", a, a.getQualifier());
            return null;
        }

        // col 6: Evidence_Type
        String ecoId = getEcoIds().get(a.getEvidence());
        if( ecoId==null ) {
            counters.increment("unknownEvidence");
            logExcluded("UNKNOWN_EVIDENCE", a, "");
            return null;
        }

        if( !Utils.isStringEmpty(a.getGeneProductId()) ) {
            counters.increment("geneProductFormDropped");
        }

        return "RGD:" + a.getObjectId()
            + '\t' + negation
            + '\t' + relationId
            + '\t' + a.getTermAcc()
            + '\t' + a.getReferences()
            + '\t' + ecoId
            + '\t' + Utils.defaultString(a.getWithInfo())
            + '\t' + getInteractingTaxon(a.getTaxon())
            + '\t' + formatDate(a.getCreatedDate())
            + '\t' + a.getDataSrc()
            + '\t' + convertExtensions(a, counters)
            + '\t' // col 12: Annotation_Properties
            + '\n';
    }

    // GAF col 13: 'taxon:10116' or 'taxon:10116|taxon:<interacting taxon>'
    String getInteractingTaxon( String taxon ) {
        int pos = taxon==null ? -1 : taxon.indexOf('|');
        return pos<0 ? "" : taxon.substring(pos+1).replace("taxon:", "NCBITaxon:");
    }

    // GAF date 'YYYYMMDD' to GPAD date 'YYYY-MM-DD'
    String formatDate( String gafDate ) throws Exception {
        if( gafDate==null || !gafDate.matches("[0-9]{8}") ) {
            throw new Exception("unexpected GAF date: "+gafDate);
        }
        return gafDate.substring(0, 4) + "-" + gafDate.substring(4, 6) + "-" + gafDate.substring(6);
    }

    /**
     * GAF: 'part_of(GO:0098978),part_of(UBERON:0002421)|occurs_in(UBERON:0002421)'
     * GPAD: same structure, relation labels replaced by relation ids: 'BFO:0000050(GO:0098978),...';
     * a conjunction ('|'-separated part) with a relation without known id is dropped
     */
    String convertExtensions( GoAnnotation a, CounterPool counters ) {
        String ext = a.getAnnotExtension();
        if( Utils.isStringEmpty(ext) ) {
            return "";
        }

        List<String> conjunctions = new ArrayList<>();
        for( String conjunction: ext.trim().split("\\|") ) {
            List<String> expressions = new ArrayList<>();
            for( String expr: conjunction.split(",") ) {
                Matcher m = EXTENSION_EXPR.matcher(expr.trim());
                String relationId = m.matches() ? getRelationIds().get(m.group(1)) : null;
                if( relationId==null ) {
                    expressions = null;
                    break;
                }
                expressions.add(relationId + "(" + m.group(2) + ")");
            }

            if( expressions==null ) {
                counters.increment("extensionDropped");
                logExcluded("EXTENSION_DROPPED", a, conjunction);
            } else {
                conjunctions.add(String.join(",", expressions));
            }
        }
        return String.join("|", conjunctions);
    }

    void logExcluded( String reason, GoAnnotation a, String details ) {
        logGpad.info(reason + "\tRGD:" + a.getObjectId() + "\t" + Utils.defaultString(a.getObjectSymbol())
            + "\t" + a.getTermAcc() + "\t" + a.getEvidence() + "\t" + details);
    }

    void logCount( Logger log, CounterPool counters, String counter, String msg ) {
        int count = counters.get(counter);
        if( count!=0 ) {
            log.info("   " + msg + ": " + Utils.formatThousands(count));
        }
    }

    public String getOutputFile() {
        return outputFile;
    }

    public void setOutputFile(String outputFile) {
        this.outputFile = outputFile;
    }

    public Map<String,String> getEcoIds() {
        return ecoIds;
    }

    public void setEcoIds(Map<String,String> ecoIds) {
        this.ecoIds = ecoIds;
    }

    public Map<String,String> getRelationIds() {
        return relationIds;
    }

    public void setRelationIds(Map<String,String> relationIds) {
        this.relationIds = relationIds;
    }
}
