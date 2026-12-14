package edu.mcw.rgd;

import edu.mcw.rgd.datamodel.*;
import edu.mcw.rgd.datamodel.ontology.Annotation;
import edu.mcw.rgd.datamodel.ontologyx.Aspect;
import edu.mcw.rgd.process.CounterPool;
import edu.mcw.rgd.process.Utils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.beans.factory.xml.XmlBeanDefinitionReader;
import org.springframework.core.io.FileSystemResource;

import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.Map;
import java.util.stream.Stream;

/**
 * @author hsnalabolu
 * @since Mar 21, 2019
 * create annotation file in gaf format, based on rgd annotations and go annotations
 */
public class Manager {

    private DAO dao = new DAO();
    private String version;
    private String pipelineName;
    private String outputFileRGD;
    private String outputFileProtein;
    private String goaFile;
    private Set<Integer> refRgdIdsForGoPipelines;
    private int refRgdIdForRatISO;
    private int fileSizeChangeThresholdInPercent;
    private Set<String> allowedQualifiersForMF;
    private Set<String> allowedQualifiersForBP;
    private Set<String> allowedQualifiersForCC;

    private List<String> catalyticTerms;
    private Set<String> complexTerms; // protein-containing complex GO:0032991 and its descendants
    private List<String> obsoleteTerms;
    private GpiGenerator gpiGenerator;
    private GpadGenerator gpadGenerator;
    static private Map<Integer, String> pmidMap;

    final String HEADER_COMMON_LINES = """
        !gaf-version: 2.2
        !generated-by: RGD
        !date-generated: ##DATE##
        !
        !{ The gene_association.rgd file is available at the GO Consortium website (https://geneontology.org/docs/download-go-annotations/) }
        !{ and on RGD's FTP site (https://download.rgd.mcw.edu/data_release/). The file and its contents follow the specifications laid out by the Consortium, }
        !{ currently GO Annotation File (GAF) Format 2.2 located at https://geneontology.org/docs/go-annotation-file-gaf-format-2.2/. }
        !{ This requires that some details available for certain annotations on the RGD website and/or in other annotations files found on the RGD FTP site }
        !{ must be excluded from this file in order to conform to the GOC guidelines and to correspond to GAF files from other groups. }
        !{ As of March 2021, the gene_association.rgd file is provided in gaf 2.2 format. }
        !{ As of December 2016, the gene_association.rgd file only contains 'RGD' in column 1 and RGD gene identifiers in column 2. }
        !{ As of March 2018, the gene_association.rgd file no longer includes identifiers for the original references (see below) for ISO annotations in column 6. }
        !{ For ISO annotations, entries in column 6 will be limited to RGD:1624291, RGD's internal reference which explains the assignment of GO ISO annotations to rat genes. }
        !{ The gene_protein_association.rgd file (available on the RGD ftp site at https://download.rgd.mcw.edu/data_release/) contains both RGD gene }
        !{ and UniProt protein IDs in columns 1/2. The gene_protein_association.rgd file also includes original reference IDs for rat ISO annotations, }
        !{ as well as the ID for RGD's internal reference which explains the assignment of GO ISO annotations to rat genes.  "Original reference" refers to }
        !{ the identifier(s), such as PMIDs and/or other database IDs for the references used to assign GO annotations to genes or proteins in other species }
        !{ which are then inferred to rat genes by orthology. }
        !{ Additional annotation files can be found on RGD's ftp site in the https://download.rgd.mcw.edu/data_release/annotated_rgd_objects_by_ontology/ directory }
        !{ and its "with_terms" subdirectory (https://download.rgd.mcw.edu/data_release/annotated_rgd_objects_by_ontology/with_terms/). }
        !{ The annotated_rgd_objects_by_ontology directory contains GAF-formatted files for all of RGD's ontology annotations, that is, annotations for all of }
        !{ the ontologies that RGD uses for all annotated objects from all of the species in RGD.  Files in the "with_terms" subdirectory contain the same data }
        !{ with the addition of ontology terms for human-readability as well as additional information in the form of curator notes. }
        !{ For additional information about the file formats for files in the annotated_rgd_objects_by_ontology/ directory and it's "with_terms" subdirectory }
        !{ see the README files at https://download.rgd.mcw.edu/data_release/annotated_rgd_objects_by_ontology/README and }
        !{ https://download.rgd.mcw.edu/data_release/annotated_rgd_objects_by_ontology/with_terms/WITHTERMS_README. }
        """;

    SimpleDateFormat sdt = new SimpleDateFormat("yyyyMMdd");
    SimpleDateFormat headerDate = new SimpleDateFormat("yyyy-MM-dd");
    String date11MonthAgo;

    private CounterPool counters = new CounterPool();

    Logger log = LogManager.getLogger("core");
    Logger logWarnings = LogManager.getLogger("warnings");
    Logger logRejected = LogManager.getLogger("rejected_annots");
    Logger logSuppressed = LogManager.getLogger("suppressed");
    Logger logGoRule17 = LogManager.getLogger("gorule17");

    public static void main(String[] args) throws Exception {

        DefaultListableBeanFactory bf = new DefaultListableBeanFactory();
        new XmlBeanDefinitionReader(bf).loadBeanDefinitions(new FileSystemResource("properties/AppConfigure.xml"));
        Manager manager = (Manager) (bf.getBean("manager"));

        boolean generateGpiFile = false;
        boolean multithreaded = false;
        for( String arg: args ) {
            if( arg.equals("--generateGpiFile") ) {
                generateGpiFile = true;
            }
            else if( arg.equals("--multithreaded") ) {
                multithreaded = true;
            }
        }

        try {
            if( generateGpiFile ) {
                manager.getGpiGenerator().run(manager.log, manager.dao);
            } else {
                manager.run(SpeciesType.RAT, multithreaded);
            }
        } catch (Exception e) {
            Utils.printStackTrace(e, manager.log);
            throw e;
        }
    }

    public void run( int speciesTypeKey, boolean multithreaded ) throws Exception {

        long startTime = System.currentTimeMillis();

        String species = SpeciesType.getCommonName(speciesTypeKey);
        log.info("START: " + getVersion());
        log.info("   " + dao.getConnectionInfo());
        SimpleDateFormat sdt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
        log.info("   started at "+sdt.format(new Date(startTime)));


        Calendar calendar = Calendar.getInstance();
        calendar.setTime(new Date());
        calendar.add(Calendar.DATE, -11*30); // date roughly 11 months ago
        date11MonthAgo = formatDate(calendar.getTime());


        pmidMap = dao.loadPmidMap();

        logGoRule17.info("FULL_ANNOT_KEY\tRGD_ID\tSYMBOL\tTERM_ACC\tEVIDENCE\tWITH_INFO\tDATA_SRC\tREF_RGD_ID\tNOTE");

        handleGO(species, speciesTypeKey, multithreaded);

        dumpWarnings();

        log.info("END:  time elapsed: " + Utils.formatElapsedTime(startTime, System.currentTimeMillis()));
        log.info("===");
    }

    void handleGO(String species, int speciesTypeKey, boolean multithreaded) throws Exception {

        log.info("Getting RGD annotations for species "+ species);

        long startTime = System.currentTimeMillis();

        String headerLines = HEADER_COMMON_LINES
                .replace("#SPECIES#", species)
                .replace("##DATE##", headerDate.format(new Date(startTime)));

        Collection<Annotation> annotations = loadAnnotations(speciesTypeKey);

        TreeSet<GoAnnotation> filteredList = new TreeSet<>();

        Stream<Annotation> stream = annotations.stream();
        if( multithreaded ) {
            stream = stream.parallel();
        }
        stream.forEach( annotation -> {

            try {
                GoAnnotation result = handleAnnotation(annotation);
                if(result != null) {
                    result.setTaxon("taxon:" + SpeciesType.getTaxonomicId(speciesTypeKey));
                    synchronized (filteredList) {
                        addAnnotation(filteredList, result);
                    }
                }
            } catch( Exception e ) {
                throw new RuntimeException(e);
            }
        });

        writeGeneAssociationsFile(filteredList, headerLines);

        validateOutputFileSize();

        printStats(annotations.size(), filteredList.size());

        // GPAD file: the same RGD annotations as in the GAF file (UniProt-GOA annotations are merged in below, into the protein file only)
        getGpadGenerator().run(filteredList, dao, log);

        //SO_Utils.dumpUnexpectedSoAccIds(dao);

        if( new File(getGoaFile()).exists() ) {
            try( BufferedReader br = Utils.openReader(getGoaFile()) ) {
                String line;
                while (null != (line = br.readLine())) {

                    GoAnnotation goAnnotation = new GoAnnotation();
                    String[] tokens = line.split("[\\t]", -1);
                    if (tokens.length != 17) {
                        continue;
                    }
                    goAnnotation.setObjectId(tokens[1]);
                    goAnnotation.setObjectSymbol(tokens[2]);
                    goAnnotation.setQualifier(tokens[3]);
                    goAnnotation.setTermAcc(tokens[4]);
                    goAnnotation.setReferences(tokens[5]);
                    goAnnotation.setEvidence(tokens[6]);
                    goAnnotation.setWithInfo(tokens[7]);
                    goAnnotation.setAspect(tokens[8]);
                    goAnnotation.setObjectName(tokens[9]);
                    goAnnotation.setMeshOrOmimId(tokens[10]);
                    goAnnotation.setObjectType(tokens[11]);
                    goAnnotation.setTaxon(tokens[12]);
                    goAnnotation.setCreatedDate(tokens[13]);
                    goAnnotation.setDataSrc(tokens[14]);
                    goAnnotation.setAnnotExtension(tokens[15]);
                    goAnnotation.setGeneProductId(tokens[16]);

                    // the goa file processed here is from UniProt
                    // and for all rows the object type is 'protein' and that is conformant with GAF 2.2 spec
                    //String soName = SO_Utils.getSoName(Integer.parseInt(goAnnotation.getObjectId()), dao);
                    //goAnnotation.setObjectType(soName);

                    if( Utils.isStringEmpty(goAnnotation.getCreatedDate()) ) {
                        throw new Exception("EMPTY CREATED DATE: "+line);
                    }

                    addAnnotation(filteredList, goAnnotation);
                }
            }
        } else {
            log.warn("   WARNING: failed to find file "+getGoaFile());
        }

        SO_Utils.dumpUnexpectedSoAccIds(dao);

        BufferedWriter bw = Utils.openWriter(getOutputFileProtein());
        bw.write(headerLines);
        for( GoAnnotation g:filteredList ){
            writeLine(bw,g);
        }
        bw.close();
    }

    // GoAnnotation equality ignores the date, so annotations that become identical after GAF processing
    // (e.g. ISO annotations with original references replaced by GO_REF:0000121) collapse into one line;
    // keep the earliest date (yyyyMMdd strings), so the exported date does not depend on processing order
    void addAnnotation( TreeSet<GoAnnotation> list, GoAnnotation a ) {
        if( !list.add(a) ) {
            GoAnnotation kept = list.floor(a);
            if( Utils.stringsCompareTo(a.getCreatedDate(), kept.getCreatedDate()) < 0 ) {
                kept.setCreatedDate(a.getCreatedDate());
            }
        }
    }

    void printStats( int annotationsSize, int filteredListSize ) {

        int obsolete = counters.get("obsolete");
        int notForCuration = counters.get("notForCuration");
        int notGene = counters.get("notGene");
        int gorule6 = counters.get("gorule6");
        int ndAnnotations = counters.get("ndAnnotations");
        int ipiInCatalytic = counters.get("ipiInCatalytic");
        int icWithoutWith = counters.get("icWithoutWith");
        int idaWithWith = counters.get("idaWithWith");
        int ipiWithoutWith = counters.get("ipiWithoutWith");
        int ibaAnnot = counters.get("ibaAnnot");
        int ipiAnnot = counters.get("ipiAnnot");
        int badQualifier = counters.get("badQualifier");
        int noQualifier = counters.get("noQualifier");
        int uniProtKbReplacements = counters.get("uniProtKbReplacements");
        int geneProductFormIdCleared = counters.get("geneProductFormIdCleared");
        int rgdIdsInWithInfoReplaced = counters.get("rgdIdsInWithInfoReplaced");
        int rgdIdsInWithInfoUnexpectedSpecies = counters.get("rgdIdsInWithInfoUnexpectedSpecies");
        int rgdIdsInWithInfoMultipleSwissProt = counters.get("rgdIdsInWithInfoMultipleSwissProt");
        int ieaDateAdjusted = counters.get("ieaDateAdjusted");
        int ieaDateAsIs = counters.get("ieaDateAsIs");
        int gorule5 = counters.get("gorule5");

        log.info("=====");
        log.info("Total Number of GO Annotations in RGD: " + annotationsSize);
        log.info("Total Number of Annotations Sent to GO from RGD: " + filteredListSize);
        log.info(" Annotations to Obsolete terms: " + obsolete );
        log.info(" NotForCuration Annotations: " + notForCuration );
        log.info(" Not gene Annotations: " + notGene );
        log.info("GORULE:0000006 violations (IEP/HEP to non-BP) suppressed from GAF: " + gorule6 + " (see logs/suppressed.log)");
        log.info("No Data (ND) evidence code Annotations: " + ndAnnotations );
        log.info("IPI Annotations to Catalytic Terms: " + ipiInCatalytic );
        if( gorule5!=0 ) {
            log.info("GORULE:0000005 violations: IEA, ISS, ISO, ISM, ISA, IBA, RCA annotations are not allowed for direct annotations to protein binding GO:0005515 or GO:0005488 binding:" + gorule5);
        }
        log.info("GORULE:0000016 violations: IC annotations must have a WITH field:" + icWithoutWith );
        log.info("GORULE:0000017 violations: IDA annotations with a WITH field: " + idaWithWith
                + " (WITH stripped from GAF, annotations kept; see logs/gorule17.log)");
        log.info("GORULE:0000018 violations: IPI annotations must have a WITH field:" + ipiWithoutWith );
        log.info("IBA annotations from other sources: "+ ibaAnnot );
        log.info("IPI annotations to root terms with null WITH field: " + ipiAnnot  );
        if( badQualifier!=0 ) {
            log.info("annotations with invalid qualifiers (other than NOT, contributes_to, colocalizes_with, ...): " + badQualifier);
        }
        if( noQualifier!=0 ) {
            log.info("annotations with no qualifiers has been supplied with default gaf 2.2 qualifiers: " + noQualifier);
            int complexPartOf = counters.get("noQualifierComplexPartOf");
            if( complexPartOf!=0 ) {
                log.info("   incl. CC annotations to protein-containing complexes supplied with 'part_of': " + complexPartOf);
            }
        }
        if( uniProtKbReplacements!=0 ) {
            log.info("annotations with source field 'UniProtKB' replaced with 'UniProt': " + uniProtKbReplacements);
        }
        if( geneProductFormIdCleared!=0 ) {
            log.info("ISO annotations with cleared GENE_PRODUCT_FORM_ID field: " + geneProductFormIdCleared);
        }
        if( rgdIdsInWithInfoReplaced!=0 ) {
            log.info("ISO annotations with RGD IDs in WITH field replaced with MGI/SwissProt ids: " + rgdIdsInWithInfoReplaced);
        }
        if( rgdIdsInWithInfoUnexpectedSpecies!=0 ) {
            log.info("ISO annotations with RGD IDs in WITH field has species other than mouse/human: " + rgdIdsInWithInfoUnexpectedSpecies);
        }
        if( rgdIdsInWithInfoMultipleSwissProt!=0 ) {
            log.info("ISO annotations with RGD IDs in WITH field has multiple SwissPro mappings: " + rgdIdsInWithInfoMultipleSwissProt);
        }
        if( ieaDateAdjusted!=0 ) {
            log.info("IEA annotations with CREATED_DATE adjusted: " + ieaDateAdjusted);
        }
        if( ieaDateAsIs!=0 ) {
            log.info("IEA annotations with CREATED_DATE left as-is: " + ieaDateAsIs);
        }
        int evidenceIsoToIea = counters.get("evidenceIsoToIea");
        int evidenceIssToIea = counters.get("evidenceIssToIea");
        if( evidenceIsoToIea!=0 ) {
            log.info("ISO evidence codes converted to IEA at write time: " + evidenceIsoToIea);
        }
        if( evidenceIssToIea!=0 ) {
            log.info("ISS evidence codes converted to IEA at write time: " + evidenceIssToIea);
        }
    }

    // load annotations, ordered by (RGD_ID,TERM_ACC)
    Collection<Annotation> loadAnnotations(int speciesTypeKey) throws Exception {

        List<Annotation> annotations = new ArrayList<>();

        annotations.addAll(dao.getAnnotationsBySpecies(speciesTypeKey, Aspect.BIOLOGICAL_PROCESS));
        annotations.addAll(dao.getAnnotationsBySpecies(speciesTypeKey, Aspect.MOLECULAR_FUNCTION));
        annotations.addAll(dao.getAnnotationsBySpecies(speciesTypeKey, Aspect.CELLULAR_COMPONENT));

        // dbg
        //AnnotationDAO aadao = new AnnotationDAO();
        //annotations.addAll(aadao.getAnnotations(1559763, "GO:0000398"));

        catalyticTerms = dao.getAllActiveTermDescandantAccIds("GO:0003824");
        complexTerms = new HashSet<>(dao.getAllActiveTermDescandantAccIds("GO:0032991"));
        complexTerms.add("GO:0032991");
        obsoleteTerms = dao.getObsoleteTermsForGO();

        return deconsolidateAnnotations(annotations);
    }

    /**
     * in RGD, we store pipeline annotations in consolidated form,
     * f.e. XREF_SOURCE: MGI:MGI:1100157|MGI:MGI:3714678|PMID:17476307|PMID:9398843
     *      NOTES:       MGI:MGI:2156556|MGI:MGI:2176173|MGI:MGI:2177226  (MGI:MGI:1100157|PMID:9398843), (MGI:MGI:3714678|PMID:17476307)
     * but GO spec says, REFERENCES column 6 can contain at most one PMID
     * so we must deconsolidate RGD annotations
     * what means we must split them into multiple, f.e.
     *    XREF_SOURCE1:  MGI:MGI:1100157|PMID:9398843
     *    XREF_SOURCE2:  MGI:MGI:3714678|PMID:17476307
     */
    Collection<Annotation> deconsolidateAnnotations(Collection<Annotation> annotations) throws Exception {

        int deconsolidatedAnnotsIncoming = 0;
        int deconsolidatedAnnotsCreated = 0;

        List<Annotation> result = new ArrayList<>(annotations.size());

        for( Annotation a: annotations ) {

            String xrefSrc = Utils.defaultString(a.getXrefSource());
            int posPmid1 = xrefSrc.indexOf("PMID:");
            int posPmid2 = xrefSrc.lastIndexOf("PMID:");
            if( !(posPmid1>=0 && posPmid2>posPmid1) ) {
                // only one PMID, annotation is already GO spec compliant
                result.add(a);
                continue;
            }
            deconsolidatedAnnotsIncoming++;

            if( a.getNotes()==null ) {
                log.warn("WARNING! CANNOT DECONSOLIDATE ANNOTATION! SKIPPING IT: notes info missing (null)");
                continue;
            }
            int parPos = a.getNotes().indexOf("(");
            if( parPos<0 ) {
                log.warn("WARNING! CANNOT DECONSOLIDATE ANNOTATION! SKIPPING IT: notes info missing");
                continue;
            }
            String notesOrig = a.getNotes().substring(0, parPos).trim();

            // multi PMID annotation: deconsolidate it
            String[] xrefs = xrefSrc.split("[\\|\\,]");
            for( ;; ){
                // extract PMID from xrefSrc
                String pmid = null;
                for( int i=0; i<xrefs.length; i++ ) {
                    if( xrefs[i].startsWith("PMID:") ) {
                        pmid = xrefs[i];
                        xrefs[i] = "";
                        break;
                    }
                }
                if( pmid==null ) {
                    break;
                }

                // find corresponding PMID info in NOTES field
                int pmidPos = a.getNotes().indexOf(pmid);
                if( pmidPos<0 ) {
                    log.warn("WARNING! CANNOT DECONSOLIDATE ANNOTATION! SKIPPING IT: notes info missing PMID");
                    continue;
                }
                int parStartPos = a.getNotes().lastIndexOf("(", pmidPos);
                int parEndPos = a.getNotes().indexOf(")", pmidPos);
                if( parStartPos<0 || parEndPos<parStartPos ) {
                    log.warn("WARNING! CANNOT DECONSOLIDATE ANNOTATION! SKIPPING IT: notes info malformed PMID");
                    continue;
                }
                String xrefInfo = a.getNotes().substring(parStartPos+1, parEndPos);

                Annotation ann = (Annotation)a.clone();
                ann.setXrefSource(xrefInfo);
                ann.setNotes(notesOrig);
                result.add(ann);
                deconsolidatedAnnotsCreated++;
            }
        }

        log.info(deconsolidatedAnnotsIncoming+" incoming annotations deconsolidated into "+deconsolidatedAnnotsCreated+" annotations");

        return result;
    }

    // https://github.com/geneontology/go-site/blob/master/metadata/rules/gorule-0000005.md
    // IEA, ISS, ISO, ISM, ISA, IBA, RCA annotations are not allowed for direct annotations to 'protein binding GO:0005515 or GO:0005488 binding
    final static Set<String> GORULE5_EVIDENCELIST = new HashSet<>(Arrays.asList("IEA", "ISS", "ISO", "ISM", "ISA", "IBA", "RCA"));

    // GORULE:0000006 - IEP/HEP evidence codes are restricted to the Biological Process ('P') ontology
    static boolean isGoRule6Violation(String evidence, String aspect) {
        return ("IEP".equals(evidence) || "HEP".equals(evidence)) && !"P".equals(aspect);
    }

    // GORULE:0000017 - IDA annotations must not have a With/From entry
    // (GAF 2.2: WITH cardinality must be 0 for IDA; the same holds for TAS, NAS and ND)
    static boolean isGoRule17Violation(String evidence, String withInfo) {
        return "IDA".equals(evidence) && withInfo != null && !withInfo.trim().isEmpty();
    }

    GoAnnotation handleAnnotation(Annotation a) throws Exception {

        GoAnnotation goAnnotation = new GoAnnotation();

        // Check for Gene Object Type and remove the annotation without it
        if( a.getRgdObjectKey() == RgdId.OBJECT_KEY_GENES ) {

            String soName = SO_Utils.getSoName(a.getAnnotatedObjectRgdId(), dao);
            goAnnotation.setObjectType(soName);
        } else {
            log.info(a.getKey() + " to term" + a.getTermAcc() + " is not annotated to a gene.");
            counters.increment("notGene");
            return null;
        }

        //GORules:
        if( !qcQualifier(a) ) {
            return null;
        }

        // GORULE:0000026
        if(a.getEvidence().equals("IBA") && !a.getDataSrc().equals("PAINT")) {
            log.debug(a.getTermAcc() +" is an IBA annotation: Annotation skipped");
            counters.increment("ibaAnnot");
            return null;
        }

        // GORULE:0000020
        //Check for obsolete terms and filter them
        if(obsoleteTerms.contains(a.getTermAcc())){
            log.debug(a.getTermAcc() +" is an Obsolete Term: Annotation skipped");
            counters.increment("obsolete");
            return null;
        }

        // GORULE:0000010
        //Convert DB reference to RGD|PMID reference if ref_rgd_id is not null
        // ref_rgd_id is null -- use non-null XREF_SOURCE as dbReference
        int refRgdId = a.getRefRgdId()!=null && a.getRefRgdId()>0 ? a.getRefRgdId() : 0;
        if( refRgdId>0 ) {
            goAnnotation.setReferences("RGD:" + refRgdId);
            String pmid = pmidMap.get(refRgdId);
            if( pmid!=null ){
                goAnnotation.setReferences(goAnnotation.getReferences() + "|PMID:" + pmid);
            }
        } else {
            if(a.getXrefSource() != null )
                goAnnotation.setReferences(a.getXrefSource());
        }

        // https://github.com/geneontology/go-site/blob/master/metadata/rules/gorule-0000017.md
        // GORULE:0000017: IDA annotations must not have a With/From entry.
        // This must run BEFORE validateWithInfo(), which blanks WITH for IDA/NAS/ND/TAS;
        // the previous check ran after the blanking and could never fire.
        // The annotation is valid once WITH is removed, so it stays in the GAF (GO treats the rule
        // as 'report'); the violation is counted and logged so the FULL_ANNOT row can be fixed
        // (f.e. self-binding terms must be IPI with the gene's own RGD ID in WITH).
        if( isGoRule17Violation(a.getEvidence(), a.getWithInfo()) ) {
            counters.increment("idaWithWith");
            logGoRule17.info(a.getKey()+"\t"+a.getAnnotatedObjectRgdId()+"\t"+checkNull(a.getObjectSymbol())
                    +"\t"+checkNull(a.getTermAcc())+"\t"+checkNull(a.getEvidence())+"\t"+checkNull(a.getWithInfo())
                    +"\t"+checkNull(a.getDataSrc())+"\t"+(a.getRefRgdId()==null ? "" : "RGD:"+a.getRefRgdId())
                    +"\tWITH stripped from GAF; if a binding partner is known, use IPI");
        }

        // check for Pub Med id in this field, if it exists tack it on to the dbReference field
        // Remove WithInfo for evidence Codes IDA,NAS,ND and TAS
        validateWithInfo( goAnnotation, a );

        counters.add("rgdIdsInWithInfoReplaced", normalizeWithInfoForISO(goAnnotation, a));


        // https://github.com/geneontology/go-site/blob/master/metadata/rules/gorule-0000005.md
        // IEA, ISS, ISO, ISM, ISA, IBA, RCA annotations are not allowed for direct annotations to protein binding GO:0005515 or GO:0005488 binding
        if( (a.getTermAcc().equals("GO:0005515") || a.getTermAcc().equals("GO:0005488"))) {

            if( GORULE5_EVIDENCELIST.contains(a.getEvidence()) ) {
                counters.increment("gorule5");
                return null;
            }
        }


        // review: GO consortium rule GO:0000002 and GO consortium rule GO:0000003
        // review: "protein binding" annotation -- GO:0005515 -- must have evidence 'IPI' and non-null WITH field
        // review: "binding" annotation -- GO:0005488 -- must have evidence 'IPI' and non-null WITH field
        if( (a.getTermAcc().equals("GO:0005515") || a.getTermAcc().equals("GO:0005488"))) {

            // https://github.com/geneontology/go-site/blob/master/metadata/rules/gorule-0000005.md
            // IEA, ISS, ISO, ISM, ISA, IBA, RCA annotations are not allowed for direct annotations to 'protein binding GO:0005515 or GO:0005488 binding
            if(a.getEvidence().equals("IPI")) {
                if (goAnnotation.getWithInfo().length() == 0) {
                    counters.increment("ipiAnnot");
                    return null;
                }
            } else { counters.increment("ipiAnnot");
                return null;}
            log.debug(a.getTermAcc() +" is an "+a.getEvidence()+ " annotation. Only IPI annotation with a non-null WITH field are allowed.");

        }

        // https://github.com/geneontology/go-site/blob/master/metadata/rules/gorule-0000006.md
        // IEP and HEP annotations are restricted to terms from Biological Process ontology
        // (reviewed on Dec 12, 2022)
        if( isGoRule6Violation(a.getEvidence(), a.getAspect()) ) {
            counters.increment("gorule6");
            logSuppressed.info(a.getAnnotatedObjectRgdId()+"\t\t"+checkNull(a.getTermAcc())
                    +"\t"+checkNull(a.getEvidence())+"\t"+checkNull(a.getAspect())+"\t"+checkNull(a.getDataSrc())
                    +"\tGORULE:0000006 IEP/HEP restricted to Biological Process");
            return null;
        }

        // GO consortium rule GO:0000007
        //IPI annotations should not be used with catalytic molecular function terms
        if(a.getEvidence().equals("IPI")  && catalyticTerms.contains(a.getTermAcc())) {
            log.info(a.getTermAcc() +" is an "+a.getEvidence()+ " annotation. They should not be used with catalytic molecular terms." );
            counters.increment("ipiInCatalytic");
            return null;
        }

        //GO consortium rule GO:0000008
        //Check for Not4Curation Go terms
        if( !dao.isForCuration(a.getTermAcc()) ) {
            counters.increment("notForCuration");
            logWarning(" term "+a.getTerm()+" is Not4Curation! annotation skipped" );
            return null;
        }




        // GO consortium rule GO:0000011:
        // The No Data (ND) evidence code should be used for annotations to the root nodes only

        // CASE 1: evidence.code = 'ND' AND term.acc NOT IN ( 'GO:0005575', 'GO:0003674', 'GO:0008150' )
        if( a.getEvidence().equals("ND") && a.getTermAcc().startsWith("GO:")
                && !(a.getTermAcc().equals("GO:0005575") || a.getTermAcc().equals("GO:0003674") || a.getTermAcc().equals("GO:0008150")) ) {
            log.info(a.getTermAcc() +" is an ND annotation. Fails rule GO:0000011");
            counters.increment("ndAnnotations");
            return null;
        }

        // CASE 2: evidence.code != 'ND' AND term.acc IN ( 'GO:0005575', 'GO:0003674', 'GO:0008150' )
        if( !a.getEvidence().equals("ND")
                && (a.getTermAcc().equals("GO:0005575") || a.getTermAcc().equals("GO:0003674") || a.getTermAcc().equals("GO:0008150")) ) {
            log.info(a.getTermAcc() +" is not an ND annotation.Fails rule GO:0000011");
            counters.increment("ndAnnotations");
            return null;
        }

        // CASE 3: evidence.code = 'ND' AND term.acc IN ( 'GO:0005575', 'GO:0003674', 'GO:0008150' )
        // and xref_db NOT IN( 'GO_REF:0000015', 'RGD:1598407')
        if( a.getEvidence().equals("ND")
                && (a.getTermAcc().equals("GO:0005575") || a.getTermAcc().equals("GO:0003674") || a.getTermAcc().equals("GO:0008150")) ) {

            if( !goAnnotation.getReferences().equals("GO_REF:0000015") && !goAnnotation.getReferences().equals("RGD:1598407") ) {
                goAnnotation.setReferences("GO_REF:0000015");
            }
        }

        // https://github.com/geneontology/go-site/blob/master/metadata/rules/gorule-0000016.md
        // IC annotations require a WITH field
        if( a.getEvidence().equals("IC") && goAnnotation.withInfo.length()==0 ) {
            log.info("Annot to RGD:"+a.getAnnotatedObjectRgdId()+", "+a.getTermAcc() + ", SRC="+a.getDataSrc()+" failed GORULE:0000016: IC annotations require a WITH field");
            counters.increment("icWithoutWith");
            return null;
        }

        // GORULE:0000017 (IDA annotations must not have a With/From entry) is checked above,
        // before validateWithInfo() blanks the WITH field

        // https://github.com/geneontology/go-site/blob/master/metadata/rules/gorule-0000018.md
        // IPI annotations require a With/From entry
        if( a.getEvidence().equals("IPI") && goAnnotation.withInfo.length()==0 ) {
            log.info("Annot to RGD:"+a.getAnnotatedObjectRgdId()+", "+a.getTermAcc() + ", SRC="+a.getDataSrc()+" failed GORULE:0000018: IPI annotations require a WITH field");
            counters.increment("ipiWithoutWith");
            return null;
        }



        // GO consortium rule GO:0000029:
        // IEA annotations over a year old should be removed.
        Date createdDate = a.getOriginalCreatedDate();
        if( createdDate==null ) {
            createdDate = a.getCreatedDate();
        }
        String sCreatedDate = formatDate(createdDate);
        goAnnotation.setCreatedDate(sCreatedDate);

        if( a.getTermAcc().startsWith("GO:") && a.getEvidence().equals("IEA") ) {
            if( Utils.stringsCompareTo(sCreatedDate, date11MonthAgo)<0 ) {
                if( getRefRgdIdsForGoPipelines().contains(a.getRefRgdId()) ) {
                    Calendar calendar = Calendar.getInstance();
                    calendar.setTime(new Date());
                    calendar.add(Calendar.DATE, -90); // created date should be 3 months back from the current date
                    goAnnotation.setCreatedDate(formatDate(calendar.getTime()));
                } else {
                    goAnnotation.setCreatedDate(formatDate(a.getLastModifiedDate()));
                }
                counters.increment("ieaDateAdjusted");
            } else {
                counters.increment("ieaDateAsIs");
            }
        }
        if( Utils.isStringEmpty(goAnnotation.getCreatedDate()) ) {
            throw new Exception("EMPTY CREATED DATE");
        }

        //DB Abbreviation Check for WormBase and UniProt
        if(a.getDataSrc().equalsIgnoreCase("WormBase"))
            goAnnotation.setDataSrc("WB");
        else
        if(a.getDataSrc().equalsIgnoreCase("UniProtKB")) {
            goAnnotation.setDataSrc("UniProt");
            counters.increment("uniProtKbReplacements");
        } else
            goAnnotation.setDataSrc(a.getDataSrc());

        goAnnotation.setObjectId(a.getAnnotatedObjectRgdId().toString());
        goAnnotation.setObjectSymbol(a.getObjectSymbol());
        goAnnotation.setAspect(a.getAspect());
        goAnnotation.setObjectName(a.getObjectName());
        goAnnotation.setMeshOrOmimId("");
        goAnnotation.setTermAcc(a.getTermAcc());
        goAnnotation.setEvidence(a.getEvidence());
        goAnnotation.setQualifier(a.getQualifier());
        goAnnotation.setAnnotExtension(a.getAnnotationExtension());

        // clear GENE_PRODUCT_FORM_ID for ISO annotations
        // reason: ISO annotations are usually made via orthology, and original GENE_PRODUCT_FORM_ID
        //          cannot be transferred to ISO annotation because it comes from other species
        String geneProductFormId = a.getGeneProductFormId();
        if( a.getEvidence().equals("ISO") && !Utils.isStringEmpty(geneProductFormId) ) {
            geneProductFormId = "";
            counters.increment("geneProductFormIdCleared");
        }
        goAnnotation.setGeneProductId(geneProductFormId);

        String references = mergeWithXrefSource(goAnnotation.getReferences(), a.getXrefSource(), goAnnotation.getDataSrc(), goAnnotation.getEvidence(), a.getRefRgdId(), a);
        goAnnotation.setReferences(references);

        return goAnnotation;
    }

    void validateWithInfo( GoAnnotation goAnnotation, Annotation a ) {

        goAnnotation.setWithInfo(a.getWithInfo());
        if ( goAnnotation.getWithInfo() == null) {
            goAnnotation.setWithInfo("");
        } else {
            if ( goAnnotation.getWithInfo().contains("PMID:") ) {
                if( goAnnotation.getReferences().length()>0 )
                    goAnnotation.setReferences(goAnnotation.getReferences() +  '|');
                goAnnotation.setReferences(goAnnotation.getReferences()+goAnnotation.withInfo);
            }

            if ( a.getEvidence().equals("IDA") || a.getEvidence().equals("NAS") || a.getEvidence().equals("ND") || a.getEvidence().equals("TAS") ) {
                goAnnotation.setWithInfo("");
            }
            else {
                goAnnotation.setWithInfo( validateWithInfo(goAnnotation.getWithInfo(), a) );
            }
        }
    }

    String validateWithInfo( String withInfo, Annotation a ) {

        withInfo = withInfo.trim();
        if( withInfo.isEmpty() ) {
            return withInfo;
        }

        // it could be empty, or '|'-separated; one of [DB:gene_symbol, DB:gene_id, DB:protein_name, DB:sequence_id, GO:GO_id, CHEBI:CHEBI_id]
        // LOGIC: we ensure, that all '|'-separated parts have ':'-separated parts, if not, we supply 'RGD:'
        String[] parts = withInfo.split("[\\|\\,]");
        Set<String> withIds = new TreeSet<>();
        for( String part: parts ) {
            if( part.indexOf(':')<0 ) {
                part = "RGD:"+part.trim();
                log.warn("*** WARNING! unexpected with_info ["+withInfo+"] for RGD:"+a.getAnnotatedObjectRgdId()+", "+a.getEvidence()+", "+a.getTermAcc());
            }

            // convert ensembl:xxx into ENSEMBL:xxx
            else if( part.startsWith("ensembl") ) {
                part = part.toUpperCase();
            }

            withIds.add(part);
        }
        return Utils.concatenate(withIds, "|");
    }

    private boolean qcQualifier(Annotation a) {
        //GO consortium rule GO:0000001
        if( Utils.isStringEmpty(a.getQualifier()) ) {
            // no qualifier in the annotation: supply a default qualifier
            if( a.getAspect().equals("F") ) {
                a.setQualifier("enables");
            } else if( a.getAspect().equals("P") ) {
                a.setQualifier("involved_in");
            } else {
                a.setQualifier(getDefaultQualifierForCC(a.getTermAcc()));
            }
            counters.increment("noQualifier");
        }
        else if( a.getQualifier().equals("NOT") ) {
            // no qualifier in the annotation: supply a default qualifier
            if( a.getAspect().equals("F") ) {
                a.setQualifier("NOT|enables");
            } else if( a.getAspect().equals("P") ) {
                a.setQualifier("NOT|involved_in");
            } else {
                a.setQualifier("NOT|" + getDefaultQualifierForCC(a.getTermAcc()));
            }
            counters.increment("noQualifier");
        }
        else {
            Set<String> allowedQualifiers = null;
            if( a.getAspect().equals("F") ) {
                allowedQualifiers = getAllowedQualifiersForMF();
            } else
            if( a.getAspect().equals("P") ) {
                allowedQualifiers = getAllowedQualifiersForBP();
            } else
            if( a.getAspect().equals("C") ) {
                allowedQualifiers = getAllowedQualifiersForCC();
            }
            if( !allowedQualifiers.contains(a.getQualifier()) ) {
                log.warn("*** RGD:"+a.getAnnotatedObjectRgdId()+" "+a.getTermAcc()+": qualifier "+ a.getQualifier() + " violates gorule 0000001: Annotation skipped");
                log.warn("*** allowed qualifiers: ["+Utils.concatenate(allowedQualifiers, ", ")+"]");
                counters.increment("badQualifier");
                return false;
            }
        }
        return true;
    }

    // GO default relation for CC: 'part_of' for protein-containing complex (GO:0032991) and its descendants, 'located_in' otherwise
    String getDefaultQualifierForCC( String termAcc ) {
        if( complexTerms.contains(termAcc) ) {
            counters.increment("noQualifierComplexPartOf");
            return "part_of";
        }
        return "located_in";
    }

    private String mergeWithXrefSource(String references, String xrefSource, String dataSrc, String evidence, int refRgdId, Annotation a) {

        Set<String> refs = new TreeSet<>();

        String[] objs = references.split("[\\|\\,\\;]");
        Collections.addAll(refs, objs);

        if( !Utils.isStringEmpty(xrefSource) ) {
            objs = xrefSource.split("[\\|\\,\\;]");
            Collections.addAll(refs, objs);
        }

        //May 2020: per request from GO consortium regarding ISS/ISO annotations from RGD
        // sample REFERENCES field: MGI:MGI:3603471|PMID:14644759|RGD:1624291
        //
        // *Only* the RGD reference should be outputted in this case, since the other 2 IDs correspond to the original data,
        // they do not provide evidence for the ISO annotation
        if( dataSrc.equals("RGD") && (evidence.equals("ISS") || evidence.equals("ISO")) ) {

            // remove all non RGD: entries
            refs.removeIf(ref ->
                !ref.startsWith("RGD:")
            );

            // https://github.com/geneontology/go-site/blob/master/metadata/gorefs.yaml
            if( refRgdId == getRefRgdIdForRatISO() ) {
                refs.add("GO_REF:0000121");
            }
        }

        qcPipelineRefs(refs, a);

        return Utils.concatenate(refs, "|");
    }

    // there cannot be multiple RGD xrefs; if there are, the low priority ones are removed
    void qcPipelineRefs( Set<String> refs, Annotation a ) {

        int rgdRefCount = 0;
        for( String ref: refs ) {
            if( ref.startsWith("RGD:") ) {
                rgdRefCount++;
            }
        }
        if( rgdRefCount <= 1 ) {
            return;
        }

        // ref rgd ids for GO pipelines, from low to high priority
        List<String> goPipelinesRgdIds = new ArrayList<>();
        for( int refRgdId: getRefRgdIdsForGoPipelines() ) {
            goPipelinesRgdIds.add( "RGD:"+refRgdId );
        }
        goPipelinesRgdIds.add( "RGD:"+getRefRgdIdForRatISO() );

        // remove pipeline RGD IDs until at most one RGD id is left
        if( rgdRefCount>1 ) {

            for( String goPipelineRgdId: goPipelinesRgdIds ) {
                if( refs.contains(goPipelineRgdId)) {
                    refs.remove(goPipelineRgdId);
                    rgdRefCount--;
                    if( rgdRefCount==1 ) {
                        break;
                    }
                }
            }
        }

        while( rgdRefCount>1 ) {

            // remove one RGD ID at random
            for( String r: refs ) {
                if( r.startsWith("RGD:") ) {
                    refs.remove(r);
                    rgdRefCount--;
                    log.warn("WARNING! removed non-pipeline REF_RGD_ID "+r+"  full_annot_key="+a.getKey());
                    break;
                }
            }
        }

        if( refs.size()>2 ) {
            log.warn("WARNING! unexpected count of references: "+Utils.concatenate(refs, "|"));
        }
    }

    /// Apr 2021: if ISO annotation contains RGD id in WITH field, replace it with MGI id for mouse, and UniProt Swiss id for human
    // return nr of ids replaced
    int normalizeWithInfoForISO(GoAnnotation rec, Annotation a) throws Exception {
        if( !(a.getEvidence().equals("ISO") && rec.getWithInfo().contains("RGD:")) ) {
            return 0;
        }

        int replacedIds = 0;
        String newWithInfo = null;

        // process all RGD IDs
        String[] objIds = rec.getWithInfo().split("[\\|\\,]");
        for( String objId: objIds ) {
            if( !objId.startsWith("RGD:") ) {
                continue;
            }

            // determine species: human or mouse
            int rgdId = Integer.parseInt(objId.substring(4));
            RgdId id = dao.getId(rgdId);
            if( id.getSpeciesTypeKey()==SpeciesType.MOUSE ) {
                List<XdbId> xdbIds = dao.getXdbIds(rgdId, XdbId.XDB_KEY_MGD);
                if( xdbIds.isEmpty() ) {
                    logWarning("  WARNING: cannot find MGI ID for RGD:"+rgdId);
                    continue;
                }
                if( xdbIds.size()>1 ) {
                    logWarning("  WARNING: multiple MGI IDs for RGD:"+rgdId);
                } else {
                    String mgiId = xdbIds.get(0).getAccId();
                    newWithInfo = rec.getWithInfo().replace(objId, mgiId);
                    replacedIds++;
                }
            }
            else if( id.getSpeciesTypeKey()==SpeciesType.HUMAN ) {
                XdbId uniprotId = null;
                List<XdbId> xdbIds = dao.getXdbIds(rgdId, XdbId.XDB_KEY_UNIPROT);
                if( xdbIds.isEmpty() ) {
                    logWarning("  WARNING: cannot find UNIPROT IDs for RGD:"+rgdId);
                } else if( xdbIds.size()>1 ) {
                    XdbId swissProtId = null;
                    for( XdbId xdbId: xdbIds ) {
                        if( Utils.defaultString(xdbId.getSrcPipeline()).contains("Swiss") ) {
                            if( swissProtId == null ) {
                                swissProtId = xdbId;
                            } else {
                                logWarning("  WARNING: multiple SWISS PROT IDs for RGD:"+rgdId);
                                counters.increment("rgdIdsInWithInfoMultipleSwissProt");
                            }
                        }
                    }
                    uniprotId = swissProtId;
                } else {
                    uniprotId = xdbIds.get(0);
                }

                if( uniprotId!=null ) {
                    String accId = "UniProtKB:"+uniprotId.getAccId();
                    newWithInfo = rec.getWithInfo().replace(objId, accId);
                    replacedIds++;
                }
            }
            else {
                logWarning("   WARNING: unexpected species type for RGD:"+rgdId);
                counters.increment("rgdIdsInWithInfoUnexpectedSpecies");
            }
        }

        if( newWithInfo!=null ) {

            // get rid of duplicates
            TreeSet<String> ids = new TreeSet<>();
            for( String id: newWithInfo.split("[\\|\\,]") ) {
                ids.add(id);
            }
            rec.setWithInfo( Utils.concatenate(ids, "|"));
        }

        return replacedIds;
    }

    void writeGeneAssociationsFile(Collection<GoAnnotation> annotations, String headerLines) throws Exception {

        log.info("writing "+annotations.size()+" annotations into "+getOutputFileRGD()+" ...");

        BufferedWriter bw = Utils.openWriter(getOutputFileRGD());
        bw.write(headerLines);

        for( GoAnnotation annotation: annotations ) {
            writeLine(bw, annotation);
        }
        bw.close();

        log.debug("   file written. OK");
    }

    synchronized String formatDate(Date dt) {
        return dt != null ? sdt.format(dt) : "";
    }

    void writeLine(BufferedWriter writer, GoAnnotation rec) throws Exception{

        // GORULE:0000006 - IEP/HEP annotations are restricted to the Biological Process ontology.
        // Hard guard at the single emission point so violators are never written to the GAF,
        // regardless of source (RGD db annotations or the merged UniProt-GOA file).
        if( isGoRule6Violation(rec.getEvidence(), rec.getAspect()) ) {
            counters.increment("gorule6");
            logSuppressed.info(rec.getObjectId()+"\t"+checkNull(rec.getObjectSymbol())+"\t"+checkNull(rec.getTermAcc())
                    +"\t"+checkNull(rec.getEvidence())+"\t"+checkNull(rec.getAspect())+"\t"+checkNull(rec.getDataSrc())
                    +"\tGORULE:0000006 IEP/HEP restricted to Biological Process");
            return;
        }

        // GORULE:0000017 - guard at the single emission point, regardless of source:
        // IDA rows must never carry a WITH value. Db annotations never reach this point with WITH set
        // (validateWithInfo blanks it), so this only affects rows merged from the UniProt-GOA file.
        if( isGoRule17Violation(rec.getEvidence(), rec.getWithInfo()) ) {
            counters.increment("idaWithWith");
            logGoRule17.info("\t"+rec.getObjectId()+"\t"+checkNull(rec.getObjectSymbol())+"\t"+checkNull(rec.getTermAcc())
                    +"\t"+checkNull(rec.getEvidence())+"\t"+checkNull(rec.getWithInfo())+"\t"+checkNull(rec.getDataSrc())
                    +"\t\tWITH stripped at write time (GOA merge path)");
            rec.setWithInfo("");
        }

        if( Utils.isStringEmpty(rec.getCreatedDate()) ) {
            throw new Exception("EMPTY CREATED DATE");
        }

        // column contents must comply with GAF 2.0 format
        writer.append("RGD")
                .append('\t')
                .append(rec.getObjectId())
                .append('\t')
                .append(checkNull(rec.getObjectSymbol()))
                .append('\t')
                .append(checkNull(rec.getQualifier()))
                .append('\t')
                .append(checkNull(rec.getTermAcc()))
                .append('\t')
                .append(checkNull(rec.getReferences()))
                .append('\t')
                .append(checkNull(rec.getEvidence())) // TEMPORARILY DISABLED 2026-04-23: restore convertEvidence(...) to re-enable ISO/ISS -> IEA conversion
                .append('\t')
                .append(checkNull(rec.getWithInfo()))
                .append('\t')
                .append(checkNull(rec.getAspect()))
                .append('\t')
                .append(checkNull(rec.getObjectName()))
                .append('\t')
                .append(checkNull(rec.getMeshOrOmimId()))
                .append('\t')
                .append(checkNull(rec.getObjectType()))
                .append('\t')
                .append(checkNull(rec.getTaxon()))
                .append('\t')
                .append(checkNull(rec.getCreatedDate()))
                .append('\t')
                .append(checkNull(rec.getDataSrc()))
                .append('\t')
                .append(checkNull(rec.getAnnotExtension()))
                .append('\t')
                .append(checkNull(rec.getGeneProductId()))
                .append('\n');
    }

    String convertEvidence(String evidence) {
        if( "ISO".equals(evidence) ) {
            counters.increment("evidenceIsoToIea");
            return "IEA";
        }
        if( "ISS".equals(evidence) ) {
            counters.increment("evidenceIssToIea");
            return "IEA";
        }
        return checkNull(evidence);
    }

    /** the generated file size cannot differ in size more than 5% compared to the last 3 archived files
     *
     */
    void validateOutputFileSize() throws Exception {

        log.debug("validating output file size for "+getOutputFileRGD());

        File file = new File(getOutputFileRGD());
        long fileSize = file.length();
        String fileNamePrefix = file.getName()+".";

        // load archived files
        File dir = new File(file.getParent());
        File[] files = dir.listFiles(new FilenameFilter() {
            @Override
            public boolean accept(File dir, String name) {
                return name.startsWith(fileNamePrefix);
            }
        });
        // order archived files by last-modified-time, the most recent ones at the top
        Arrays.sort(files, new Comparator<File>() {
            @Override
            public int compare(File o1, File o2) {
                long res = o2.lastModified() - o1.lastModified();
                if( res<0 ) {
                    return -1;
                } else if( res>0 ) {
                    return 1;
                } else {
                    return 0;
                }
            }
        });

        // compute average file size from 5 most recent backup files
        long fileSizeSum = 0;
        int i;
        for( i=0; i<5 && i<files.length; i++ ) {
            fileSizeSum += files[i].length();
        }
        if( fileSizeSum>0 ) {
            long avgBackupFileSize = fileSizeSum / i;

            // determine allowable file size boundaries
            long minAllowableFileSize = (100 - getFileSizeChangeThresholdInPercent()) * avgBackupFileSize / 100;
            long maxAllowableFileSize = (100 + getFileSizeChangeThresholdInPercent()) * avgBackupFileSize / 100;

            if( fileSize < minAllowableFileSize || fileSize > maxAllowableFileSize ) {
                throw new Exception("File size for "+file.getAbsolutePath()+" of "+fileSize+" is outside of allowed range ["+minAllowableFileSize+", "+maxAllowableFileSize+"]");
            }
        }

        log.debug("   OK");
    }

    public String checkNull(String str) {
        return str==null ? "" : str.trim();
    }


    CounterPool warnings = new CounterPool();
    void logWarning(String msg) {
        warnings.increment(msg);
    }

    void dumpWarnings() {
        logWarnings.debug(warnings.dumpAlphabetically());
    }

    public void setVersion(String version) {
        this.version = version;
    }

    public String getVersion() {
        return version;
    }

    public void setPipelineName(String pipelineName) {
        this.pipelineName = pipelineName;
    }

    public String getPipelineName() {
        return pipelineName;
    }

    public Set<Integer> getRefRgdIdsForGoPipelines() {
        return refRgdIdsForGoPipelines;
    }

    public  void setRefRgdIdsForGoPipelines(Set<Integer> refRgdIdsForGoPipelines) {
        this.refRgdIdsForGoPipelines = refRgdIdsForGoPipelines;
    }

    public int getRefRgdIdForRatISO() {
        return refRgdIdForRatISO;
    }

    public void setRefRgdIdForRatISO(int refRgdIdForRatISO) {
        this.refRgdIdForRatISO = refRgdIdForRatISO;
    }

    public String getGoaFile() {
        return goaFile;
    }

    public void setGoaFile(String goaFile) {
        this.goaFile = goaFile;
    }

    public String getOutputFileRGD() {
        return outputFileRGD;
    }

    public void setOutputFileRGD(String outputFileRGD) {
        this.outputFileRGD = outputFileRGD;
    }

    public String getOutputFileProtein() {
        return outputFileProtein;
    }

    public void setOutputFileProtein(String outputFileProtein) {
        this.outputFileProtein = outputFileProtein;
    }

    public void setFileSizeChangeThresholdInPercent(int fileSizeChangeThresholdInPercent) {
        this.fileSizeChangeThresholdInPercent = fileSizeChangeThresholdInPercent;
    }

    public int getFileSizeChangeThresholdInPercent() {
        return fileSizeChangeThresholdInPercent;
    }

    public Set<String> getAllowedQualifiersForMF() {
        return allowedQualifiersForMF;
    }

    public void setAllowedQualifiersForMF(Set<String> allowedQualifiersForMF) {
        this.allowedQualifiersForMF = allowedQualifiersForMF;
    }

    public Set<String> getAllowedQualifiersForBP() {
        return allowedQualifiersForBP;
    }

    public void setAllowedQualifiersForBP(Set<String> allowedQualifiersForBP) {
        this.allowedQualifiersForBP = allowedQualifiersForBP;
    }

    public Set<String> getAllowedQualifiersForCC() {
        return allowedQualifiersForCC;
    }

    public void setAllowedQualifiersForCC(Set<String> allowedQualifiersForCC) {
        this.allowedQualifiersForCC = allowedQualifiersForCC;
    }

    public GpiGenerator getGpiGenerator() {
        return gpiGenerator;
    }

    public void setGpiGenerator(GpiGenerator gpiGenerator) {
        this.gpiGenerator = gpiGenerator;
    }

    public GpadGenerator getGpadGenerator() {
        return gpadGenerator;
    }

    public void setGpadGenerator(GpadGenerator gpadGenerator) {
        this.gpadGenerator = gpadGenerator;
    }
}

