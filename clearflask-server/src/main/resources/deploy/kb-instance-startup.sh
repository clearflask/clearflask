#!/bin/bash
set -ex
umask 077
sudo aws s3 cp s3://killbill-secret/killbill.properties /var/lib/killbill/killbill.properties
sudo aws s3 cp s3://killbill-secret/killbill.conf /etc/tomcat/conf.d/killbill.conf
sudo chmod go-rwx /var/lib/killbill/killbill.properties /etc/tomcat/conf.d/killbill.conf
sudo chown tomcat:tomcat /var/lib/killbill/killbill.properties /etc/tomcat/conf.d/killbill.conf
sudo service tomcat start
